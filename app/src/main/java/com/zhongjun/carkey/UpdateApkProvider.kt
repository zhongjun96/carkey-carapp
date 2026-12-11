package com.zhongjun.carkey

import android.content.ContentProvider
import android.content.ContentValues
import android.content.Context
import android.database.Cursor
import android.net.Uri
import android.os.ParcelFileDescriptor
import java.io.File

/**
 * 把下载好的 update.apk 以 content:// 形式交给系统安装器。
 *
 * 不依赖 androidx FileProvider：车机端没有 AndroidX 依赖，这里自己实现最小
 * 只读 provider。系统安装器拿到 FLAG_GRANT_READ_URI_PERMISSION 后能读这一个文件。
 */
class UpdateApkProvider : ContentProvider() {
    companion object {
        private const val NAME = "update.apk"
        fun uriFor(ctx: Context, file: File): Uri =
            Uri.parse("content://${ctx.packageName}.updatefile/${file.name}")
    }

    override fun onCreate(): Boolean = true

    override fun getType(uri: Uri): String = "application/vnd.android.package-archive"

    override fun openFile(uri: Uri, mode: String): ParcelFileDescriptor? {
        val name = uri.lastPathSegment ?: return null
        if (name != NAME) return null
        val dir = context?.getExternalFilesDir(null) ?: return null
        val f = File(dir, NAME)
        if (!f.exists()) return null
        return ParcelFileDescriptor.open(f, ParcelFileDescriptor.MODE_READ_ONLY)
    }

    override fun query(
        uri: Uri, projection: Array<out String>?, selection: String?,
        selectionArgs: Array<out String>?, sortOrder: String?
    ): Cursor? = null

    override fun insert(uri: Uri, values: ContentValues?): Uri? = null
    override fun delete(uri: Uri, selection: String?, selectionArgs: Array<out String>?): Int = 0
    override fun update(
        uri: Uri, values: ContentValues?, selection: String?,
        selectionArgs: Array<out String>?
    ): Int = 0
}
