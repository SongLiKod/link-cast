package app.linkcast.cast

import android.content.ContentValues
import android.content.Context
import android.graphics.Bitmap
import android.os.Build
import android.os.Environment
import android.provider.MediaStore
import android.util.Log
import java.io.File
import java.io.FileOutputStream
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/** 截图保存：Android 10+ 走 MediaStore（无需存储权限），9 及以下写公共 Pictures 目录 */
object Screenshots {
    private const val TAG = "LinkCastShot"

    fun saveBitmap(ctx: Context, bitmap: Bitmap, prefix: String): Boolean {
        val name = "$prefix-${SimpleDateFormat("yyyyMMdd-HHmmss", Locale.US).format(Date())}.jpg"
        return try {
            if (Build.VERSION.SDK_INT >= 29) {
                val values = ContentValues().apply {
                    put(MediaStore.Images.Media.DISPLAY_NAME, name)
                    put(MediaStore.Images.Media.MIME_TYPE, "image/jpeg")
                    put(MediaStore.Images.Media.RELATIVE_PATH, "Pictures/LinkCast")
                }
                val uri = ctx.contentResolver.insert(MediaStore.Images.Media.EXTERNAL_CONTENT_URI, values)
                    ?: return false
                ctx.contentResolver.openOutputStream(uri)?.use {
                    bitmap.compress(Bitmap.CompressFormat.JPEG, 92, it)
                } ?: return false
                true
            } else {
                @Suppress("DEPRECATION")
                val dir = File(Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_PICTURES), "LinkCast")
                if (!dir.exists() && !dir.mkdirs()) return false
                FileOutputStream(File(dir, name)).use {
                    bitmap.compress(Bitmap.CompressFormat.JPEG, 92, it)
                }
                true
            }
        } catch (t: Throwable) {
            Log.w(TAG, "save failed: ${t.message}")
            false
        }
    }
}
