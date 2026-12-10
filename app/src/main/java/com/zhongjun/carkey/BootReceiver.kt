package com.zhongjun.carkey

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent

/**
 * 车机开机自启：用户已经在 App 里选过 CarKey（prefs 里有 MAC）就自动把
 * 前台服务拉起来，不用每次手动点一遍。
 *
 * 触发来源（参考配套车机端 2.8）：
 *   · 开机 / 快速开机 / 锁屏前开机；
 *   · 安装更新、亮屏解锁（USER_PRESENT）；
 *   · 60 秒一次的 KEEP 看护闹钟；
 *   · 开机后 8/20/90 秒的补拉（系统引导层还没退干净时第一次可能起不来）。
 */
class BootReceiver : BroadcastReceiver() {
    companion object {
        val ACTIONS = setOf(
            Intent.ACTION_BOOT_COMPLETED,
            Intent.ACTION_LOCKED_BOOT_COMPLETED,
            Intent.ACTION_MY_PACKAGE_REPLACED,
            Intent.ACTION_USER_PRESENT,
            "android.intent.action.QUICKBOOT_POWERON",
            "android.intent.action.HTC.QUICKBOOT_POWERON",
            KeepAlarm.ACTION_KEEP,
            KeepAlarm.ACTION_REPAIR,
        )
    }

    override fun onReceive(ctx: Context, intent: Intent) {
        val action = intent.action ?: return
        if (action !in ACTIONS) return

        Logs.init(ctx)
        val mac = ctx.getSharedPreferences(PushService.PREFS, 0)
            .getString(PushService.KEY_MAC, null)

        /* KEEP / REPAIR 是看护：服务活着就不打扰；死了就补拉。 */
        val keep = action == KeepAlarm.ACTION_KEEP || action == KeepAlarm.ACTION_REPAIR
        if (keep && PushService.alive) {
            Logs.w("boot", "$action -> alive, skip")
            return
        }
        /* 每次解锁都会来 USER_PRESENT，服务已经在跑就不重复拉。 */
        if (action == Intent.ACTION_USER_PRESENT && PushService.alive) {
            Logs.w("boot", "USER_PRESENT -> alive, skip")
            return
        }

        Logs.w("boot", "boot event $action, mac=$mac, alive=${PushService.alive}")

        /* 闹钟本身要一直续着：服务还没起来也要先把看护链装上。 */
        KeepAlarm.schedule(ctx)

        if (mac.isNullOrBlank()) {
            Logs.w("boot", "no mac, keep alarm armed only")
            return
        }

        runCatching { PushService.start(ctx) }

        /* 开机那几秒系统服务还没就绪，第一次拉起可能被系统打回。
           8/20/90 秒各补一次；平时（解锁/看护）8 秒就够。 */
        val reboot = action == Intent.ACTION_BOOT_COMPLETED ||
            action == Intent.ACTION_LOCKED_BOOT_COMPLETED ||
            action == "android.intent.action.QUICKBOOT_POWERON" ||
            action == "android.intent.action.HTC.QUICKBOOT_POWERON"
        if (reboot) {
            KeepAlarm.repairSoon(ctx, 8_000L)
            KeepAlarm.repairSoon(ctx, 20_000L)
            KeepAlarm.repairSoon(ctx, 90_000L)
        } else {
            KeepAlarm.repairSoon(ctx, 8_000L)
        }
    }
}
