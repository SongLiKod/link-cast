package app.linkcast.cast

import android.content.Context
import android.net.Uri
import android.util.Log
import org.json.JSONObject
import java.io.IOException
import java.nio.ByteBuffer
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import kotlin.math.ceil

/**
 * 发送文件给观看端（§6.6）：与 web 端 FileTransfer 使用同一套数据通道协议。
 *
 * meta → 等 meta_ack → 二进制分片 [u8=1][u16 idLen][id][u32 index][payload] → done。
 * 观看端回传 received/downloaded 后继续更新面板状态。
 */
class FileSender(
    private val ctx: Context,
    private val log: (String) -> Unit,
    private val sendText: (String) -> Boolean,
    private val sendBinary: (ByteBuffer) -> Boolean,
    private val bufferedAmount: () -> Long,
    private val onState: (state: String, progress: Int, error: String?) -> Unit,
    /** 背压阈值：投屏零卡模式下由 CastEngine 降到 256KB */
    private val maxBufferedBytes: Long = 1024 * 1024,
) {
    @Volatile
    var active: Boolean = false
        private set

    private var fileId: String = ""
    private var fileName: String = ""
    private var ackLatch: CountDownLatch? = null
    @Volatile private var ackOk = false
    @Volatile private var ackReason: String? = null
    @Volatile private var progressPercent = 0
    @Volatile private var cancelled = false
    @Volatile private var cancelReason = "发送方取消"

    fun matches(id: String): Boolean = id.isNotEmpty() && id == fileId

    /** 返回 true 表示这个帧属于本次发送（已处理） */
    fun onText(text: String): Boolean {
        val frame = try {
            JSONObject(text)
        } catch (_: Exception) {
            return false
        }
        if (frame.optString("ch") != "file") return false
        val id = frame.optString("fileId")
        if (!matches(id)) return false
        when (frame.optString("t")) {
            "meta_ack" -> {
                ackOk = frame.optBoolean("ok", false)
                ackReason = frame.optString("reason").takeIf { it.isNotBlank() }
                ackLatch?.countDown()
            }
            "received" -> onState("received", 100, null)
            "downloaded" -> onState("downloaded", 100, null)
            "abort" -> onState("failed", progressPercent, frame.optString("reason").ifBlank { "对端中止" })
            else -> return false
        }
        return true
    }

    fun send(uri: Uri, name: String, size: Long, mime: String, id: String) {
        fileId = id
        fileName = name
        active = true
        cancelled = false
        cancelReason = "发送方取消"
        progressPercent = 0
        ackOk = false
        ackReason = null
        val totalChunks = maxOf(1L, ceil(size.toDouble() / FileReceiver.CHUNK_SIZE).toLong())
        onState("waiting", 0, null)
        var started = false
        try {
            val meta = JSONObject()
                .put("ch", "file")
                .put("t", "meta")
                .put("fileId", id)
                .put("name", name)
                .put("size", size)
                .put("mime", mime)
                .put("totalChunks", totalChunks)
            val latch = CountDownLatch(1)
            ackLatch = latch
            if (!sendText(meta.toString())) throw IOException("文件通道未就绪")
            if (!latch.await(ACK_TIMEOUT_SECONDS, TimeUnit.SECONDS)) {
                if (cancelled) {
                    onState("cancelled", 0, cancelReason)
                } else {
                    onState("timeout", 0, "等待观看端接受超时")
                }
                return
            }
            if (cancelled) {
                sendText(abortFrame(id, cancelReason))
                onState("cancelled", progressPercent, cancelReason)
                return
            }
            if (!ackOk) {
                onState("rejected", 0, ackReason ?: "观看端拒绝接收")
                return
            }
            started = true
            onState("sending", 0, null)
            ctx.contentResolver.openInputStream(uri)?.use { input ->
                val buffer = ByteArray(FileReceiver.CHUNK_SIZE)
                var index = 0
                var sent = 0L
                while (true) {
                    if (cancelled) throw IOException(cancelReason)
                    val n = input.read(buffer)
                    if (n < 0) break
                    while (bufferedAmount() > maxBufferedBytes) Thread.sleep(40)
                    val chunk = if (n == buffer.size) buffer else buffer.copyOf(n)
                    if (!sendBinary(encodeChunk(id, index, chunk))) throw IOException("文件通道中断")
                    sent += n
                    index++
                    val pct = if (size > 0) ((sent * 100) / size).toInt().coerceIn(0, 100) else 0
                    if (pct != progressPercent) {
                        progressPercent = pct
                        onState("sending", pct, null)
                    }
                }
                if (index.toLong() != totalChunks) throw IOException("读取长度与文件大小不一致")
            } ?: throw IOException("无法读取所选文件")
            if (!sendText(
                    JSONObject()
                        .put("ch", "file")
                        .put("t", "done")
                        .put("fileId", id)
                        .toString(),
                )
            ) {
                throw IOException("文件通道中断")
            }
            progressPercent = 100
            onState("sent", 100, null)
            log("已发送 $name（$size B / $totalChunks 片）")
        } catch (e: Exception) {
            if (cancelled || started) sendText(abortFrame(id, if (cancelled) cancelReason else (e.message ?: "发送失败")))
            if (cancelled) {
                onState("cancelled", progressPercent, cancelReason)
            } else {
                onState("failed", progressPercent, e.message ?: "发送失败")
            }
            log("发送文件${if (cancelled) "取消" else "失败"}：${e.message}")
        } finally {
            active = false
        }
    }

    /** 取消正在等待接受/正在发送的文件 */
    fun cancel(reason: String = "发送方取消") {
        if (!active) return
        cancelReason = reason
        cancelled = true
        ackLatch?.countDown()
    }

    /** 提醒观看端接收/下载 */
    fun remind(): Boolean {
        if (fileId.isEmpty()) return false
        val frame = JSONObject()
            .put("ch", "file")
            .put("t", "remind")
            .put("fileId", fileId)
            .put("name", fileName)
        return sendText(frame.toString())
    }

    private fun abortFrame(id: String, reason: String): String =
        JSONObject()
            .put("ch", "file")
            .put("t", "abort")
            .put("fileId", id)
            .put("reason", reason)
            .toString()

    private fun encodeChunk(id: String, index: Int, payload: ByteArray): ByteBuffer {
        val idBytes = id.toByteArray(Charsets.UTF_8)
        val buf = ByteBuffer.allocate(1 + 2 + idBytes.size + 4 + payload.size)
        buf.put(1)
        buf.putShort(idBytes.size.toShort())
        buf.put(idBytes)
        buf.putInt(index)
        buf.put(payload)
        buf.flip()
        return buf
    }

    companion object {
        private const val TAG = "LinkCastFileSend"
        private const val ACK_TIMEOUT_SECONDS = 60L
    }
}
