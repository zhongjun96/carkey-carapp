package com.zhongjun.carkey

import android.content.Context
import android.util.Log
import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/**
 * 落盘日志：车机上一直断连、数据不对，光看界面看不出来，所以所有关键事件
 * 都写进一个文本文件（应用外部目录，adb 也能直接 pull）：
 *
 *   /sdcard/Android/data/com.zhongjun.carkey/files/carkey.log
 *
 * 文件超过 512KB 就转存成 carkey.prev.log，只留两代。
 */
object Logs {
    private const val MAX = 512 * 1024
    private const val PREV = "carkey.prev.log"

    private var file: File? = null
    private val fmt = SimpleDateFormat("MM-dd HH:mm:ss.SSS", Locale.US)
    private val lock = Any()

    fun init(ctx: Context) {
        val dir = ctx.getExternalFilesDir(null) ?: ctx.filesDir
        val f = File(dir, "carkey.log")
        synchronized(lock) {
            runCatching {
                if (f.exists() && f.length() > MAX) {
                    val prev = File(dir, PREV)
                    if (prev.exists()) prev.delete()
                    f.renameTo(prev)
                }
            }
            file = f
        }
    }

    fun path(): String = file?.absolutePath ?: "(未初始化)"

    fun w(tag: String, msg: String) {
        Log.i("CarKeyApp.$tag", msg)
        val f = file ?: return
        val line = "${fmt.format(Date())} [$tag] $msg\n"
        synchronized(lock) {
            runCatching { f.appendText(line) }
        }
    }

    fun readAll(maxBytes: Int = 600_000): String {
        val f = file ?: return "(日志未初始化)"
        return runCatching {
            val len = f.length().toInt()
            if (len <= maxBytes) f.readText()
            else f.readText().takeLast(maxBytes)
        }.getOrElse { "(读日志失败: ${it.message})" }
    }
}
