package com.zhongjun.carkey

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent

/**
 * 车机开机自启：用户已经在 App 里选过 CarKey（prefs 里有 MAC）就自动把
 * 前台服务拉起来，不用每次手动点一遍。
 */
class BootReceiver : BroadcastReceiver() {
    companion object {
        /* DiLink 上 BOOT_COMPLETED 不一定来：快速启动发 QUICKBOOT_POWERON，
           解锁/上电发 USER_PRESENT，装完 APK 只有 MY_PACKAGE_REPLACED。
           全都接一遍（BYDMate 也是这么干的）。 */
        val ACTIONS = setOf(
            Intent.ACTION_BOOT_COMPLETED,
            Intent.ACTION_LOCKED_BOOT_COMPLETED,
            Intent.ACTION_MY_PACKAGE_REPLACED,
            Intent.ACTION_USER_PRESENT,
            "android.intent.action.QUICKBOOT_POWERON",
            "android.intent.action.HTC.QUICKBOOT_POWERON",
        )
    }

    override fun onReceive(ctx: Context, intent: Intent) {
        val action = intent.action ?: return
        if (action !in ACTIONS) return
        /* 服务已经在跑就别重复拉（USER_PRESENT 每次解锁都会来） */
        if (action == Intent.ACTION_USER_PRESENT && PushService.state != "未启动") return
        val mac = ctx.getSharedPreferences(PushService.PREFS, 0)
            .getString(PushService.KEY_MAC, null)
        Logs.init(ctx)
        Logs.w("app", "boot event $action, mac=$mac")
        if (!mac.isNullOrBlank()) PushService.start(ctx)
    }
}
