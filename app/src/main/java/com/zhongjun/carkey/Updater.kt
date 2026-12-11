package com.zhongjun.carkey

import android.content.ClipData
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.Build
import org.json.JSONObject
import java.io.File
import java.net.HttpURLConnection
import java.net.URL
import java.security.MessageDigest

/**
 * 内置更新：手动点「检查更新」→ 有新版弹确认 → 手动点「安装」→ 下载 → 校验 md5 → 用本机 ADB
 * 执行 pm install 静默安装（装完自动拉起）。
 *
 * 服务端只需要一个 JSON：
 *   https://dl.zhongjun96.cn/carkey-latest.json
 *   {"versionCode":15,"versionName":"0.3.0","url":"...apk","md5":"...","notes":"..."}
 */
object Updater {

    private const val TAG = "update"
    const val MANIFEST_URL = "https://dl.zhongjun96.cn/carkey-latest.json"

    data class Info(
        val versionCode: Int,
        val versionName: String,
        val url: String,
        val md5: String,
        val notes: String,
    )

    /** 查版本：网络在主线程之外，回调也在线程里，调用方自己切 UI */
    fun check(done: (Info?, String) -> Unit) {
        Thread {
            try {
                val c = URL(MANIFEST_URL).openConnection() as HttpURLConnection
                c.connectTimeout = 8000
                c.readTimeout = 8000
                c.setRequestProperty("Cache-Control", "no-store")
                val code = c.responseCode
                val text = (if (code in 200..299) c.inputStream else c.errorStream)
                    ?.bufferedReader()?.use { it.readText() }.orEmpty()
                c.disconnect()
                if (code !in 200..299) {
                    done(null, "HTTP $code")
                    return@Thread
                }
                val o = JSONObject(text)
                done(
                    Info(
                        versionCode = o.optInt("versionCode", 0),
                        versionName = o.optString("versionName", "?"),
                        url = o.optString("url"),
                        md5 = o.optString("md5"),
                        notes = o.optString("notes"),
                    ), ""
                )
            } catch (e: Throwable) {
                Logs.w(TAG, "check failed: ${e.message}")
                done(null, e.message ?: "网络错误")
            }
        }.start()
    }

    /** 下载到应用外部目录，边下边回报百分比 */
    fun download(ctx: Context, info: Info, progress: (Int) -> Unit, done: (File?, String) -> Unit) {
        Thread {
            try {
                val dir = ctx.getExternalFilesDir(null) ?: ctx.filesDir
                val out = File(dir, "update.apk")
                if (out.exists()) out.delete()
                val c = URL(info.url).openConnection() as HttpURLConnection
                c.connectTimeout = 10000
                c.readTimeout = 30000
                val total = c.contentLength
                var got = 0L
                var lastPct = -1
                c.inputStream.use { input ->
                    out.outputStream().use { os ->
                        val buf = ByteArray(64 * 1024)
                        while (true) {
                            val n = input.read(buf)
                            if (n <= 0) break
                            os.write(buf, 0, n)
                            got += n
                            if (total > 0) {
                                val pct = (got * 100 / total).toInt()
                                if (pct != lastPct) {
                                    lastPct = pct
                                    progress(pct)
                                }
                            }
                        }
                    }
                }
                c.disconnect()
                val md5 = md5Of(out)
                if (info.md5.isNotBlank() && !md5.equals(info.md5, ignoreCase = true)) {
                    done(null, "md5 不匹配（$md5）")
                    return@Thread
                }
                Logs.w(TAG, "downloaded ${out.absolutePath} ${out.length()}B md5=$md5")
                done(out, "")
            } catch (e: Throwable) {
                Logs.w(TAG, "download failed: ${e.message}")
                done(null, e.message ?: "下载失败")
            }
        }.start()
    }

    /**
     * 静默安装：pm install 会杀掉本进程，所以把「安装 + 拉起」丢给设备上的 shell 自己跑。
     * 返回 false = ADB 不在，需要走手动安装。
     */
    fun installSilently(apk: File): Boolean {
        val adb = PushService.adb ?: return false
        if (!adb.isConnected()) return false
        val p = apk.absolutePath
        val cmd = "nohup sh -c 'pm install -r \"$p\"; sleep 4; " +
            "am start -n com.zhongjun.carkey/.MainActivity' >/dev/null 2>&1 &"
        Logs.w(TAG, "silent install: $cmd")
        return runCatching { adb.exec(cmd) != null }.getOrElse { false }
    }

    /**
     * ADB 不可用时的兜底：直接调系统安装器（官方安装界面），不引导用户去网站。
     * 用自定义 ContentProvider 把 update.apk 以 content:// 交给安装器。
     */
    fun installWithSystem(ctx: Context, apk: File): Boolean {
        return runCatching {
            val uri: Uri = UpdateApkProvider.uriFor(ctx, apk)
            val i = Intent(Intent.ACTION_VIEW).apply {
                setDataAndType(uri, "application/vnd.android.package-archive")
                clipData = ClipData.newRawUri("update.apk", uri)
                addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION or
                        Intent.FLAG_ACTIVITY_NEW_TASK)
            }
            ctx.startActivity(i)
            Logs.w(TAG, "system installer opened: $uri")
            true
        }.getOrElse {
            Logs.w(TAG, "system installer failed: ${it.message}")
            false
        }
    }

    private fun md5Of(f: File): String {
        val md = MessageDigest.getInstance("MD5")
        f.inputStream().use { ins ->
            val buf = ByteArray(64 * 1024)
            while (true) {
                val n = ins.read(buf)
                if (n <= 0) break
                md.update(buf, 0, n)
            }
        }
        return md.digest().joinToString("") { "%02x".format(it) }
    }

    fun versionText(ctx: Context): String = runCatching {
        val pi = ctx.packageManager.getPackageInfo(ctx.packageName, 0)
        "v${pi.versionName} (${if (Build.VERSION.SDK_INT >= 28) pi.longVersionCode else pi.versionCode.toLong()})"
    }.getOrElse { "v?" }
}
