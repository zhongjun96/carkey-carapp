package com.zhongjun.carkey

import android.app.AlarmManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.os.Build
import android.os.SystemClock

/**
 * 第三个「能把进程拉回来」的钩子：60 秒一次的看护闹钟。
 *
 * 参考配套车机端 2.8 的做法：开机广播 + 亮屏/解锁只是入口，真正保证
 * “服务被杀还能自己回来”的是 AlarmManager 每分钟一次的 KEEP 广播。
 * 车机常电，1 分钟一次的成本可以忽略；闹钟比 JobScheduler 更不会被系统
 * 攒着推迟。
 */
object KeepAlarm {
    const val ACTION_KEEP = "com.zhongjun.carkey.action.KEEP"
    const val ACTION_REPAIR = "com.zhongjun.carkey.action.REPAIR"

    private const val REQ_KEEP = 1007
    private const val REQ_REPAIR = 1008

    fun schedule(ctx: Context) {
        runCatching {
            val am = ctx.getSystemService(Context.ALARM_SERVICE) as AlarmManager
            val pi = pending(ctx, ACTION_KEEP, REQ_KEEP)
            am.cancel(pi)
            am.setInexactRepeating(
                AlarmManager.ELAPSED_REALTIME_WAKEUP,
                SystemClock.elapsedRealtime() + 60_000L,
                60_000L,
                pi
            )
            Logs.init(ctx)
            Logs.w("boot", "keep alarm scheduled 60s")
        }.onFailure { Logs.w("boot", "keep alarm failed: ${it.message}") }
    }

    /** 开机/装更新后系统还没稳，隔几秒补一次拉起；不追求精确。 */
    fun repairSoon(ctx: Context, delayMs: Long) {
        runCatching {
            val am = ctx.getSystemService(Context.ALARM_SERVICE) as AlarmManager
            /* 不同延迟用不同 requestCode，8/20/90 秒三次才不会被互相覆盖。 */
            val pi = pending(ctx, ACTION_REPAIR, REQ_REPAIR + (delayMs / 1000L).toInt())
            am.set(
                AlarmManager.ELAPSED_REALTIME_WAKEUP,
                SystemClock.elapsedRealtime() + delayMs,
                pi
            )
            Logs.init(ctx)
            Logs.w("boot", "repair alarm +${delayMs}ms")
        }.onFailure { Logs.w("boot", "repair alarm failed: ${it.message}") }
    }

    fun cancel(ctx: Context) {
        runCatching {
            val am = ctx.getSystemService(Context.ALARM_SERVICE) as AlarmManager
            am.cancel(pending(ctx, ACTION_KEEP, REQ_KEEP))
        }
    }

    private fun pending(ctx: Context, action: String, req: Int): PendingIntent {
        val i = Intent(ctx, BootReceiver::class.java).setAction(action)
        var flags = PendingIntent.FLAG_UPDATE_CURRENT
        if (Build.VERSION.SDK_INT >= 23) flags = flags or PendingIntent.FLAG_IMMUTABLE
        return PendingIntent.getBroadcast(ctx, req, i, flags)
    }
}
