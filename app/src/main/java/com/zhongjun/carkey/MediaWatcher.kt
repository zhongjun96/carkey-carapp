package com.zhongjun.carkey

import android.content.ComponentName
import android.content.Context
import android.media.MediaMetadata
import android.service.notification.NotificationListenerService
import android.util.Log

/**
 * 只要一条通知使用权（NotificationListenerService），就能用
 * MediaSessionManager.getActiveSessions() 读别的 App 的媒体会话。
 *
 * 比亚迪统一媒体中心 com.byd.mediacenter 把歌词塞在 metadata 里：
 *   com.byd.mediacenter.metadata.LYRICS
 * 拿到这条权限后不用联网、不用匹配歌名。
 *
 * 权限由 PushService 连上 ADB 后自己授予：
 *   cmd notification allow_listener com.zhongjun.carkey/.MediaWatcher
 */
class MediaWatcher : NotificationListenerService() {

    companion object {
        private const val TAG = "CarKeyApp.Media"

        @Volatile
        var connected = false
            private set

        fun component(ctx: Context) = ComponentName(ctx, MediaWatcher::class.java)
    }

    override fun onListenerConnected() {
        connected = true
        Log.i(TAG, "listener connected")
        /* 通知使用权是「系统绑定」的服务：开机会被系统连上，
           不受厂商自启动开关限制 —— 用这个时机把推送服务拉起来。 */
        Logs.init(this)
        Logs.w("boot", "media listener connected")
        val mac = getSharedPreferences(PushService.PREFS, MODE_PRIVATE)
            .getString(PushService.KEY_MAC, null)
        if (!mac.isNullOrBlank()) {
            Logs.w("boot", "listener -> start service")
            runCatching { PushService.start(this) }
        }
        KeepAlive.schedule(this)
    }

    override fun onListenerDisconnected() {
        connected = false
        Log.w(TAG, "listener disconnected")
    }
}
