package com.zhongjun.carkey

import android.content.Context
import com.zhongjun.carkey.adb.AdbProtocolClient

/**
 * 一次性诊断：把 BYD autoservice 的 dump 抓下来看看它到底注册了哪些属性。
 * 如果 dump 里带属性名，就能直接找到方向盘角度；不带的话再退回盲扫。
 */
object Diag {

    /** 每个版本跑一次，避免每次都拉一堆日志 */
    internal fun runOnce(ctx: Context, adb: AdbProtocolClient) {
        val sp = ctx.getSharedPreferences(PushService.PREFS, Context.MODE_PRIVATE)
        val want = 2
        if (sp.getInt("diag_ver", 0) >= want) return
        sp.edit().putInt("diag_ver", want).apply()

        Thread {
            try {
                Logs.w("diag", "== service list (auto) ==")
                val svc = adb.exec("service list | grep -i -E 'auto|byd'") ?: ""
                logLines("diag", svc, 12)

                Logs.w("diag", "== dumpsys autoservice (head 120) ==")
                val dump = adb.exec("dumpsys autoservice 2>/dev/null | head -120") ?: ""
                logLines("diag", dump, 120)

                Logs.w("diag", "== scan bodywork module 0x29400000 prop 0..0x30 ==")
                val sb = StringBuilder()
                for (p in 0..0x30 step 2) {
                    val fid = 0x29400000 + p
                    val out = adb.exec("service call autoservice 5 i32 1001 i32 $fid") ?: continue
                    val m = Regex("""Parcel\(\s*[0-9a-fA-F]+\s+([0-9a-fA-F]{8})""").find(out)
                    if (m != null) sb.append("p=0x%02X v=%s ".format(p, m.groupValues[1]))
                }
                Logs.w("diag", sb.toString())
            } catch (e: Throwable) {
                Logs.w("diag", "failed: ${e.message}")
            }
        }.start()
    }

    private fun logLines(tag: String, text: String, max: Int) {
        text.split('\n').take(max).forEach { Logs.w(tag, it.take(180)) }
    }
}
