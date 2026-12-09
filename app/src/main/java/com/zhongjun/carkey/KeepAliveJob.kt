package com.zhongjun.carkey

import android.app.job.JobInfo
import android.app.job.JobParameters
import android.app.job.JobScheduler
import android.app.job.JobService
import android.content.ComponentName
import android.content.Context

/**
 * 第二个“能被系统拉起”的钩子：持久化 Job。
 *
 * 为什么需要它：DiLink 上 BOOT_COMPLETED 经常压根不发（车机是休眠/唤醒模型），
 * 而厂商的「自启动」开关不打开时，第三方 App 的静态广播根本收不到。
 * JobScheduler 的 setPersisted(true) 由系统在开机后重新排期 —— 是系统主动
 * 启动我们进程，不依赖那个开关。
 */
class KeepAliveJob : JobService() {
    override fun onStartJob(params: JobParameters?): Boolean {
        Logs.init(this)
        Logs.w("boot", "keepalive job fired")
        val mac = getSharedPreferences(PushService.PREFS, MODE_PRIVATE)
            .getString(PushService.KEY_MAC, null)
        if (!mac.isNullOrBlank()) {
            Logs.w("boot", "job -> start service")
            runCatching { PushService.start(this) }
        }
        return false
    }

    override fun onStopJob(params: JobParameters?): Boolean = false
}

object KeepAlive {
    private const val JOB_ID = 1001

    fun schedule(ctx: Context) {
        runCatching {
            val js = ctx.getSystemService(Context.JOB_SCHEDULER_SERVICE) as JobScheduler
            js.cancel(JOB_ID)
            val info = JobInfo.Builder(JOB_ID, ComponentName(ctx, KeepAliveJob::class.java))
                .setPersisted(true)                 // 重启后由系统重新排期
                .setMinimumLatency(1500)
                .setOverrideDeadline(8000)          // 最迟 8 秒内一定跑
                .build()
            val r = js.schedule(info)
            Logs.w("boot", "keepalive job scheduled=$r")
        }.onFailure { Logs.w("boot", "keepalive schedule failed: ${it.message}") }
    }
}
