package com.zhongjun.carkey

import android.content.Context
import android.os.Build
import java.net.HttpURLConnection
import java.net.URL
import java.net.URLEncoder

/**
 * 一键上报：把本地日志 POST 到 log.zhongjun96.cn，服务端按日期存成 txt。
 * 返回的相对路径会显示在界面上，也可以直接在浏览器里打开列表页。
 */
object LogUploader {
    private const val ENDPOINT = "https://log.zhongjun96.cn/upload"

    fun upload(ctx: Context, token: String, done: (Boolean, String) -> Unit) {
        Thread {
            var ok = false
            var msg = ""
            try {
                val body = buildBody(ctx)
                val dev = URLEncoder.encode(
                    (Build.MODEL ?: "carkey").replace(' ', '_'), "UTF-8"
                )
                val url = "$ENDPOINT?device=$dev&kind=txt&token=$token"
                val c = URL(url).openConnection() as HttpURLConnection
                c.requestMethod = "POST"
                c.doOutput = true
                c.connectTimeout = 15000
                c.readTimeout = 40000
                c.setRequestProperty("Content-Type", "text/plain; charset=utf-8")
                c.outputStream.use { it.write(body.toByteArray(Charsets.UTF_8)) }
                val code = c.responseCode
                val text = (if (code in 200..299) c.inputStream else c.errorStream)
                    ?.bufferedReader()?.use { it.readText() }?.trim().orEmpty()
                ok = code in 200..299
                msg = if (ok) text else "HTTP $code $text"
                c.disconnect()
            } catch (e: Throwable) {
                msg = e.message ?: e.javaClass.simpleName
            }
            Logs.w("upload", "ok=$ok $msg")
            done(ok, msg)
        }.start()
    }

    private fun buildBody(ctx: Context): String {
        val sb = StringBuilder()
        sb.append("=== CarKey 车机端日志 ===\n")
        sb.append("time   : ${java.text.SimpleDateFormat("yyyy-MM-dd HH:mm:ss", java.util.Locale.US).format(java.util.Date())}\n")
        sb.append("device : ${Build.MANUFACTURER} ${Build.MODEL} (Android ${Build.VERSION.RELEASE}, sdk ${Build.VERSION.SDK_INT})\n")
        sb.append("app    : ${ctx.packageManager.getPackageInfo(ctx.packageName, 0).versionName}\n")
        sb.append("push   : ${PushService.state}\n")
        sb.append("mac    : ${ctx.getSharedPreferences(PushService.PREFS, 0).getString(PushService.KEY_MAC, "-")}\n")
        sb.append("logfile: ${Logs.path()}\n")
        sb.append("------- 8< -------\n")
        sb.append(Logs.readAll())
        return sb.toString()
    }
}
