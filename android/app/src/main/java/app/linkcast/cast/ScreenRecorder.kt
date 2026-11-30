package app.linkcast.cast

import android.content.ContentValues
import android.content.Context
import android.media.MediaCodec
import android.media.MediaCodecInfo
import android.media.MediaFormat
import android.media.MediaMuxer
import android.os.Build
import android.os.Environment
import android.os.ParcelFileDescriptor
import android.provider.MediaStore
import android.util.Log
import org.webrtc.EglBase
import org.webrtc.EglRenderer
import org.webrtc.GlRectDrawer
import org.webrtc.VideoTrack
import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/**
 * 发送端录屏（仅画面）：
 * 把采集到的 VideoTrack 渲染到 MediaCodec 的输入 Surface → 编码 H.264 → MediaMuxer 写 MP4。
 * 保存到相册 Movies/LinkCast（Android 10+ 走 MediaStore，不需要存储权限）。
 *
 * 说明：不重复占用 MediaProjection（Android 14 单投影限制），而是复用已采集的视频轨。
 */
class ScreenRecorder(
    private val ctx: Context,
    private val eglBase: EglBase,
    private val width: Int,
    private val height: Int,
) {
    companion object {
        private const val TAG = "LinkCastRecorder"
    }

    @Volatile
    private var recording = false
    private var codec: MediaCodec? = null
    private var muxer: MediaMuxer? = null
    private var renderer: EglRenderer? = null
    private var drainThread: Thread? = null
    private var trackIndex = -1
    @Volatile
    private var muxerStarted = false
    private var pfd: ParcelFileDescriptor? = null
    private var pendingUri: android.net.Uri? = null
    private var outFile: File? = null
    private var fileName = ""

    fun isRecording(): Boolean = recording

    fun start(track: VideoTrack): Boolean {
        if (recording) return false
        val w = (width and 1.inv()).coerceAtLeast(2)
        val h = (height and 1.inv()).coerceAtLeast(2)
        return try {
            val format = MediaFormat.createVideoFormat(MediaFormat.MIMETYPE_VIDEO_AVC, w, h).apply {
                setInteger(
                    MediaFormat.KEY_COLOR_FORMAT,
                    MediaCodecInfo.CodecCapabilities.COLOR_FormatSurface,
                )
                setInteger(MediaFormat.KEY_BIT_RATE, 4_000_000)
                setInteger(MediaFormat.KEY_FRAME_RATE, 30)
                setInteger(MediaFormat.KEY_I_FRAME_INTERVAL, 1)
            }
            val c = MediaCodec.createEncoderByType(MediaFormat.MIMETYPE_VIDEO_AVC)
            c.configure(format, null, null, MediaCodec.CONFIGURE_FLAG_ENCODE)
            val inputSurface = c.createInputSurface()
            c.start()

            val mux = createMuxer()
            if (mux == null) {
                runCatching { c.release() }
                return false
            }

            val r = EglRenderer("LinkCastRecorder")
            r.init(eglBase.eglBaseContext, EglBase.CONFIG_PLAIN, GlRectDrawer())
            r.createEglSurface(inputSurface)
            track.addSink(r)

            codec = c
            muxer = mux
            renderer = r
            recording = true
            drainThread = Thread { drain(c, mux) }.also {
                it.isDaemon = true
                it.start()
            }
            true
        } catch (t: Throwable) {
            Log.w(TAG, "start failed: ${t.message}")
            cleanup()
            false
        }
    }

    fun stop(track: VideoTrack): String? {
        if (!recording) return null
        recording = false
        runCatching { track.removeSink(renderer) }
        runCatching { renderer?.release() }
        renderer = null
        runCatching { codec?.signalEndOfInputStream() }
        runCatching { drainThread?.join(1500) }
        drainThread = null
        cleanup()
        return if (muxerStarted || pendingUri != null || outFile != null) fileName else null
    }

    private fun cleanup() {
        runCatching { codec?.stop() }
        runCatching { codec?.release() }
        codec = null
        runCatching { if (muxerStarted) muxer?.stop() }
        runCatching { muxer?.release() }
        muxer = null
        if (Build.VERSION.SDK_INT >= 29) {
            val uri = pendingUri
            if (uri != null) {
                if (muxerStarted) {
                    runCatching {
                        ctx.contentResolver.update(
                            uri,
                            ContentValues().apply { put(MediaStore.Video.Media.IS_PENDING, 0) },
                            null,
                            null,
                        )
                    }
                } else {
                    // 没录到任何帧：删掉空文件
                    runCatching { ctx.contentResolver.delete(uri, null, null) }
                }
            }
            pendingUri = null
        }
        runCatching { pfd?.close() }
        pfd = null
        muxerStarted = false
        trackIndex = -1
    }

    private fun createMuxer(): MediaMuxer? {
        fileName = "LinkCast-rec-${SimpleDateFormat("yyyyMMdd-HHmmss", Locale.US).format(Date())}.mp4"
        return try {
            if (Build.VERSION.SDK_INT >= 29) {
                val values = ContentValues().apply {
                    put(MediaStore.Video.Media.DISPLAY_NAME, fileName)
                    put(MediaStore.Video.Media.MIME_TYPE, "video/mp4")
                    put(MediaStore.Video.Media.RELATIVE_PATH, "Movies/LinkCast")
                    put(MediaStore.Video.Media.IS_PENDING, 1)
                }
                val uri = ctx.contentResolver.insert(MediaStore.Video.Media.EXTERNAL_CONTENT_URI, values)
                    ?: return null
                val fd = ctx.contentResolver.openFileDescriptor(uri, "rw") ?: return null
                pendingUri = uri
                pfd = fd
                MediaMuxer(fd.fileDescriptor, MediaMuxer.OutputFormat.MUXER_OUTPUT_MPEG_4)
            } else {
                @Suppress("DEPRECATION")
                val dir = File(Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_MOVIES), "LinkCast")
                if (!dir.exists() && !dir.mkdirs()) return null
                val f = File(dir, fileName)
                outFile = f
                MediaMuxer(f.absolutePath, MediaMuxer.OutputFormat.MUXER_OUTPUT_MPEG_4)
            }
        } catch (t: Throwable) {
            Log.w(TAG, "createMuxer failed: ${t.message}")
            null
        }
    }

    private fun drain(c: MediaCodec, mux: MediaMuxer) {
        val info = MediaCodec.BufferInfo()
        while (recording) {
            try {
                when (val index = c.dequeueOutputBuffer(info, 10_000)) {
                    MediaCodec.INFO_TRY_AGAIN_LATER -> continue
                    MediaCodec.INFO_OUTPUT_FORMAT_CHANGED -> {
                        if (!muxerStarted) {
                            trackIndex = mux.addTrack(c.outputFormat)
                            mux.start()
                            muxerStarted = true
                        }
                    }

                    else -> if (index >= 0) {
                        val buf = c.getOutputBuffer(index)
                        if (
                            buf != null && info.size > 0 &&
                            info.flags and MediaCodec.BUFFER_FLAG_CODEC_CONFIG == 0 &&
                            muxerStarted && trackIndex >= 0
                        ) {
                            buf.position(info.offset)
                            buf.limit(info.offset + info.size)
                            runCatching { mux.writeSampleData(trackIndex, buf, info) }
                        }
                        c.releaseOutputBuffer(index, false)
                        if (info.flags and MediaCodec.BUFFER_FLAG_END_OF_STREAM != 0) break
                    }
                }
            } catch (t: Throwable) {
                Log.w(TAG, "drain: ${t.message}")
                break
            }
        }
    }
}
