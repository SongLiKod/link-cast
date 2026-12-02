package app.linkcast.cast

import android.content.ContentValues
import android.content.Context
import android.net.Uri
import android.os.Build
import android.os.Environment
import android.provider.MediaStore
import android.util.Log
import org.json.JSONObject
import java.io.File
import java.io.FileInputStream
import java.io.FileOutputStream
import java.nio.ByteBuffer
import java.security.MessageDigest
import kotlin.math.ceil
import kotlin.math.max

/**
 * 文件接收（§6.6 / FR-CTRL-03）：接收观看端发来的文件并落盘到「下载」目录。
 *
 * 协议与 web/src/lib/transfer.ts 对称：
 *   meta → meta_ack(ok) → 二进制分片 [u8 type=1][u16 idLen][id][u32 index][payload] → done
 * 分片边收边写临时文件（不占内存），done 时校验数量/大小/sha256 再移入下载目录，
 * 任一环节失败都回 abort，绝不静默挂起。
 */
class FileReceiver(
    private val ctx: Context,
    private val send: (String) -> Unit,
    private val log: (String) -> Unit,
    private val allowUpload: () -> Boolean = { true },
    private val onSaved: (name: String, location: String, uri: String?) -> Unit = { _, _, _ -> },
    private val onStarted: (name: String) -> Unit = {},
) {

    private data class Saved(val location: String, val uri: String)

    private class Pending(
        val meta: JSONObject,
        val temp: File,
        val out: FileOutputStream,
        val digest: MessageDigest?,
        var received: Int,
        var lastLoggedPct: Int,
    )

    private val pending = mutableMapOf<String, Pending>()

    // ---------- 文本帧 ----------

    fun onText(text: String) {
        val f = try {
            JSONObject(text)
        } catch (_: Exception) {
            return
        }
        if (f.optString("ch") != "file") return
        when (f.optString("t")) {
            "meta" -> onMeta(f)
            "done" -> onDone(f.optString("fileId"))
            "abort" -> onAbort(f.optString("fileId"), f.optString("reason", "对端中止"))
            else -> Unit
        }
    }

    private fun onMeta(f: JSONObject) {
        val fileId = f.optString("fileId")
        val name = f.optString("name").ifBlank { "未命名文件" }
        val size = f.optLong("size", -1)
        val totalChunks = f.optInt("totalChunks", -1)
        if (fileId.isEmpty()) return

        fun reject(reason: String) {
            ack(fileId, false, reason)
            log("拒绝文件 $name：$reason")
        }

        if (!allowUpload()) {
            reject("房主尚未允许该设备上传文件")
            return
        }

        if (pending.containsKey(fileId)) {
            reject("重复的 fileId")
            return
        }
        if (size < 0 || size > MAX_BYTES) {
            reject("大小无效或超过 2GB")
            return
        }
        val expectChunks = max(1L, ceil(size.toDouble() / CHUNK_SIZE).toLong()).toInt()
        if (totalChunks != expectChunks) {
            reject("分片数不匹配（$totalChunks ≠ $expectChunks）")
            return
        }

        val temp = File(ctx.cacheDir, "rx_$fileId.part")
        val out = try {
            FileOutputStream(temp)
        } catch (e: Exception) {
            reject("无法写入临时文件: ${e.message}")
            return
        }
        val sha = f.optString("sha256")
        val digest = if (sha.isNotEmpty()) MessageDigest.getInstance("SHA-256") else null
        pending[fileId] = Pending(f, temp, out, digest, 0, -1)
        ack(fileId, true, null)
        log("开始接收 $name（$size B / $totalChunks 片）")
        onStarted(name)
    }

    private fun ack(fileId: String, ok: Boolean, reason: String?) {
        val frame = JSONObject()
            .put("ch", "file")
            .put("t", "meta_ack")
            .put("fileId", fileId)
            .put("ok", ok)
        if (reason != null) frame.put("reason", reason)
        send(frame.toString())
    }

    private fun abort(fileId: String, reason: String) {
        val p = pending.remove(fileId) ?: return
        closeQuietly(p)
        send(
            JSONObject()
                .put("ch", "file")
                .put("t", "abort")
                .put("fileId", fileId)
                .put("reason", reason)
                .toString(),
        )
        log("文件传输中止：$reason")
    }

    // ---------- 二进制分片 ----------

    fun onBinary(buffer: ByteBuffer) {
        val bytes = ByteArray(buffer.remaining())
        buffer.get(bytes)
        if (bytes.size < 7 || bytes[0].toInt() != CHUNK_TYPE) return

        val idLen = ((bytes[1].toInt() and 0xff) shl 8) or (bytes[2].toInt() and 0xff)
        if (idLen <= 0 || bytes.size < 3 + idLen + 4) return
        val fileId = String(bytes, 3, idLen, Charsets.UTF_8)

        val p = pending[fileId] ?: return // 未接受的文件，丢弃分片
        val idxOff = 3 + idLen
        val index = ((bytes[idxOff].toInt() and 0xff) shl 24) or
            ((bytes[idxOff + 1].toInt() and 0xff) shl 16) or
            ((bytes[idxOff + 2].toInt() and 0xff) shl 8) or
            (bytes[idxOff + 3].toInt() and 0xff)

        if (index != p.received) {
            abort(fileId, "分片序号错乱（期望 ${p.received}，收到 $index）")
            return
        }
        val payload = bytes.copyOfRange(idxOff + 4, bytes.size)
        try {
            p.out.write(payload)
        } catch (e: Exception) {
            abort(fileId, "写入失败: ${e.message}")
            return
        }
        p.digest?.update(payload)
        p.received++

        val total = p.meta.optInt("totalChunks", 1).coerceAtLeast(1)
        val pct = p.received * 100 / total
        if (pct >= p.lastLoggedPct + 25) {
            p.lastLoggedPct = pct
            log("接收 ${p.meta.optString("name")} ${pct}%")
        }
    }

    // ---------- 收尾 ----------

    private fun onDone(fileId: String) {
        val p = pending.remove(fileId) ?: return
        val meta = p.meta
        val name = meta.optString("name").ifBlank { "未命名文件" }
        runCatching { p.out.close() }

        val size = meta.optLong("size", -1)
        val total = meta.optInt("totalChunks", -1)
        if (p.received < total) {
            fail(fileId, p, "分片缺失 ${p.received}/$total")
            return
        }
        if (p.temp.length() != size) {
            fail(fileId, p, "大小不符（${p.temp.length()} ≠ $size）")
            return
        }
        val expect = meta.optString("sha256")
        if (expect.isNotEmpty() && p.digest != null) {
            val actual = p.digest.digest().joinToString("") { "%02x".format(it) }
            if (!actual.equals(expect, ignoreCase = true)) {
                fail(fileId, p, "sha256 校验不一致")
                return
            }
        }

        val saved = save(p.temp, name, meta.optString("mime", "application/octet-stream"))
        if (saved == null) {
            fail(fileId, p, "保存到下载目录失败（存储权限不足？）")
            return
        }
        // 告知发送端：已完整收到并已保存（Android 端自动落盘到「下载」）
        send(JSONObject().put("ch", "file").put("t", "received").put("fileId", fileId).toString())
        send(JSONObject().put("ch", "file").put("t", "downloaded").put("fileId", fileId).toString())
        onSaved(name, saved.location, saved.uri)
        log("已保存 $name → ${saved.location}")
    }

    private fun fail(fileId: String, p: Pending, reason: String) {
        closeQuietly(p)
        send(
            JSONObject()
                .put("ch", "file")
                .put("t", "abort")
                .put("fileId", fileId)
                .put("reason", reason)
                .toString(),
        )
        log("文件接收失败：$reason")
    }

    private fun onAbort(fileId: String, reason: String) {
        val p = pending.remove(fileId) ?: return
        closeQuietly(p)
        log("发送端中止了 ${p.meta.optString("name")}：$reason")
    }

    private fun closeQuietly(p: Pending) {
        runCatching { p.out.close() }
        runCatching { p.temp.delete() }
    }

    // ---------- 落盘 ----------

    /** Android 10+ 走 MediaStore「下载」；更老版本回退公共目录 / 应用私有目录 */
    private fun save(temp: File, name: String, mime: String): Saved? {
        if (Build.VERSION.SDK_INT >= 29) return saveViaMediaStore(temp, name, mime)

        val publicDir = Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_DOWNLOADS)
        return try {
            publicDir.mkdirs()
            val target = uniqueFile(publicDir, name)
            val path = move(temp, target)
            if (path != null) Saved(path, Uri.fromFile(File(path)).toString())
            else saveToAppDir(temp, name)
        } catch (e: Exception) {
            Log.w(TAG, "公共目录写入失败，回退应用私有目录: $e")
            saveToAppDir(temp, name)
        }
    }

    private fun saveToAppDir(temp: File, name: String): Saved? = try {
        val dir = ctx.getExternalFilesDir(Environment.DIRECTORY_DOWNLOADS) ?: ctx.filesDir
        val target = uniqueFile(dir, name)
        val path = move(temp, target)
        if (path != null) {
            log("已存到应用私有目录（系统「下载」需存储权限）：$path")
            Saved(path, Uri.fromFile(File(path)).toString())
        } else {
            null
        }
    } catch (e: Exception) {
        Log.w(TAG, "私有目录写入失败: $e")
        null
    }

    private fun move(temp: File, target: File): String? {
        if (temp.renameTo(target)) return target.absolutePath
        temp.copyTo(target, overwrite = true)
        temp.delete()
        return target.absolutePath
    }

    private fun uniqueFile(dir: File, name: String): File {
        val clean = name.replace(Regex("[/\\\\]"), "_")
        var out = File(dir, clean)
        if (!out.exists()) return out
        val dot = clean.lastIndexOf('.')
        val base = if (dot > 0) clean.substring(0, dot) else clean
        val ext = if (dot > 0) clean.substring(dot) else ""
        var i = 1
        while (File(dir, "$base ($i)$ext").exists()) i++
        return File(dir, "$base ($i)$ext")
    }

    private fun saveViaMediaStore(temp: File, name: String, mime: String): Saved? {
        return try {
            val values = ContentValues().apply {
                put(MediaStore.MediaColumns.DISPLAY_NAME, name)
                put(MediaStore.MediaColumns.MIME_TYPE, mime)
                put(MediaStore.MediaColumns.RELATIVE_PATH, Environment.DIRECTORY_DOWNLOADS)
                put(MediaStore.MediaColumns.IS_PENDING, 1)
            }
            val resolver = ctx.contentResolver
            val uri = resolver.insert(MediaStore.Downloads.EXTERNAL_CONTENT_URI, values)
                ?: return saveToAppDir(temp, name)
            val ok = resolver.openOutputStream(uri)?.use { out ->
                FileInputStream(temp).use { input -> input.copyTo(out) } >= 0
            } ?: false
            if (!ok) {
                resolver.delete(uri, null, null)
                return saveToAppDir(temp, name)
            }
            resolver.update(
                uri,
                ContentValues().apply { put(MediaStore.MediaColumns.IS_PENDING, 0) },
                null,
                null,
            )
            temp.delete()
            Saved("下载/$name", uri.toString())
        } catch (e: Exception) {
            Log.w(TAG, "MediaStore 写入失败: $e")
            saveToAppDir(temp, name)
        }
    }

    fun close() {
        for ((id, p) in pending) {
            closeQuietly(p)
            Log.i(TAG, "丢弃未完成的接收 $id")
        }
        pending.clear()
    }

    companion object {
        private const val TAG = "LinkCastFile"

        /** 必须与 packages/protocol/src/datachannel.ts 的 FILE_CHUNK_SIZE 一致（帧头后仍需小于 SCTP 64KB） */
        const val CHUNK_SIZE = 64 * 1024 - 512
        private const val MAX_BYTES = 2L * 1024 * 1024 * 1024
        private const val CHUNK_TYPE = 1
    }
}
