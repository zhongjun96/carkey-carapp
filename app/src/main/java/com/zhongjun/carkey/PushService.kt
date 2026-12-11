package com.zhongjun.carkey

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.Service
import android.content.Context
import android.content.Intent
import android.os.Build
import android.os.IBinder
import android.util.Log
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch

/**
 * 后台常驻：读车机车况（ADB）+ 媒体中心（通知使用权）→ 通过 BLE 推给 CarKey。
 *
 * 每秒一行车况 D:，媒体有变化时补 M:（歌名/进度）和 L:（当前歌词行）。
 * 车机常电，服务用前台通知保活；车机上不需要用户操作。
 */
class PushService : Service() {

    companion object {
        const val CH_ID = "carkey_push"
        const val NOTI_ID = 1
        const val PREFS = "carkey_app"
        const val KEY_MAC = "esp32_mac"

        private const val TAG = "CarKeyApp.Push"

        /** 连接状态（只在变化时更新，不跟着每秒数据跳） */
        @Volatile var state: String = "未启动"
            private set

        /** 服务进程是否活着。看护闹钟/开机广播用它判断要不要补拉。 */
        @Volatile var alive: Boolean = false
            private set
        /** 最近一帧车况（界面单独一行显示） */
        @Volatile var dataLine: String = ""
            private set
        /** 最近一帧媒体（歌名/歌手/歌词，界面单独一行） */
        @Volatile var mediaLine: String = ""
            private set

        /** 给「内置更新」用的 ADB 会话（服务活着才有） */
        @Volatile internal var adb: com.zhongjun.carkey.adb.AdbProtocolClient? = null
            private set

        fun start(ctx: Context) {
            val i = Intent(ctx, PushService::class.java)
            if (Build.VERSION.SDK_INT >= 26) ctx.startForegroundService(i) else ctx.startService(i)
        }
    }

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private lateinit var reader: CarReader
    private lateinit var ble: BlePusher
    private lateinit var media: MediaReader

    private var listenerGranted = false
    private var lastMusic = ""
    private var lastTurn = -1

    /** 给萌宠表情用的 0.5s 差分历史（App 算阈值，固件只收 E: 代码） */
    private data class Snap(val t: Long, val p: Float, val s: Float)
    private val hist = ArrayDeque<Snap>()
    private var lastAccelAt = 0L
    private var lastBrakeAt = 0L

    private fun events(s: CarSample): List<Int> {
        val p = s.powerKw ?: return emptyList()
        val v = s.speedKmh ?: return emptyList()
        val now = android.os.SystemClock.elapsedRealtime()
        hist.addLast(Snap(now, p, v))
        while (hist.isNotEmpty() && now - hist.first().t > 1200) hist.removeFirst()
        val ref = hist.firstOrNull { now - it.t >= 400 } ?: return emptyList()
        val dp = p - ref.p
        val ds = v - ref.s
        val drive = s.gear == 4 && v > 5f     /* 4 = D */
        val out = ArrayList<Int>(2)
        if (drive && dp >= 25f && now - lastAccelAt > 2200) {
            out.add(16)
            lastAccelAt = now
        }
        if (drive && (dp <= -25f || (ds <= -8f && ref.s > 10f)) && now - lastBrakeAt > 1800) {
            out.add(17)
            lastBrakeAt = now
        }
        return out
    }

    override fun onCreate() {
        super.onCreate()
        createChannel()
        Logs.init(this)
        Logs.w("app", "service onCreate, log=${Logs.path()}")
        reader = CarReader(this)
        adb = reader.client()
        media = MediaReader(this)
        ble = BlePusher(this) { s -> state = s; updateNotification(s) }
        startForeground(NOTI_ID, notification("准备中…"))
        val mac = getSharedPreferences(PREFS, MODE_PRIVATE).getString(KEY_MAC, null)
        state = if (mac.isNullOrBlank()) "未选择 CarKey" else "连接 $mac …"
        ble.start(mac)
        alive = true
        KeepAlive.schedule(this)
        KeepAlarm.schedule(this)
        Diag.runOnce(this, reader.client())
        scope.launch { loop() }
    }

    private suspend fun loop() {
        while (scope.isActive) {
            try {
                if (!reader.isConnected()) {
                    listenerGranted = false
                    Logs.w("adb", "connect...")
                    state = "ADB 连接中…"
                    updateNotification(state)
                    if (!reader.connect()) {
                        Logs.w("adb", "connect failed")
                        state = "ADB 连不上：确认车机开发者选项里 5555 已开"
                        updateNotification(state)
                        /* ADB 不在也要发占位 D:：保持屏幕亮、别让 ESP32 把这条链路踢掉 */
                        ble.send(BlePusher.HELLO)
                        delay(5000)
                        continue
                    }
                    Logs.w("adb", "connected")
                    state = "ADB 已连接"
                    updateNotification(state)
                }

                if (!listenerGranted) listenerGranted = grantListener()

                val s = reader.sample()
                reader.debugTick()
                /* 转向灯原始值每次变化都记一笔：实车打左/右/双闪各一次，
                   日志里就能对上 0~4 到底哪个是哪个 */
                val tv = s.turn ?: -1
                if (tv != lastTurn) {
                    lastTurn = tv
                    Logs.w("turn", "raw=$tv")
                }
                dataLine = s.toLine()
                ble.send(dataLine)

                for (e in events(s)) {
                    ble.send("X:$e")
                    Logs.w("pet", "event=$e power=${s.powerKw} speed=${s.speedKmh} gear=${s.gear}")
                }

                val m = media.read()
                if (m == null && lastMusic.isNotEmpty()) {
                    /* 媒体会话没了 = 停播：发一次 playing=0，屏幕上的音符才会消失 */
                    ble.send("M:playing=0")
                    lastMusic = ""
                    mediaLine = ""
                }
                if (m != null) {
                    /* 音乐信息只在变化时发：每秒三条 BLE 写会把链路挤爆 */
                    val ml = "M:playing=${if (m.playing) 1 else 0},pos=${m.posSec}," +
                        "dur=${m.durSec},title=${m.title},artist=${m.artist}"
                    val key = "${m.playing}|${m.durSec}|${m.title}|${m.artist}"
                    if (key != lastMusic) {
                        ble.send(ml)
                        lastMusic = key
                    }

                }

                if (m != null) {
                    mediaLine = buildString {
                        if (m.title.isNotBlank()) append(m.title)
                        if (m.artist.isNotBlank()) append(" — ").append(m.artist)
                    }
                }
                val want = if (ble.isReady) "推送中（约 4 Hz）" else "等待 CarKey 连接"
                if (state != want) {
                    state = want
                    updateNotification(state)
                }
                /* 车机端长电、不心疼功耗：一轮 ≈ 160ms 采样 + 60ms 间隔 ≈ 4~5 Hz */
                delay(60)
            } catch (e: Exception) {
                Logs.w("app", "loop exception: ${e.message}")
                ble.send(BlePusher.HELLO)
                state = "异常：${e.message}"
                updateNotification(state)
                delay(2000)
            }
        }
    }

    /**
     * 用 ADB 把自己的通知使用权打开（读 MediaSession 必须有它）。
     * Android 8+ 的 cmd 和旧版的 settings 两条都试，任一条成功即可。
     */
    private fun grantListener(): Boolean {
        /* 顺手用 ADB 给自己放几个后台限制：车机上这些不比通知使用权难 */
        reader.exec("cmd appops set com.zhongjun.carkey RUN_IN_BACKGROUND allow")
        reader.exec("cmd appops set com.zhongjun.carkey RUN_ANY_IN_BACKGROUND allow")
        reader.exec("dumpsys deviceidle whitelist +com.zhongjun.carkey")

        val comp = "com.zhongjun.carkey/.MediaWatcher"
        reader.exec("cmd notification allow_listener $comp")
        if (MediaWatcher.connected) return true

        reader.exec(
            "settings put secure enabled_notification_listeners " +
                "com.zhongjun.carkey/.MediaWatcher"
        )
        // 给系统一点时间连上监听器
        try {
            Thread.sleep(500)
        } catch (_: InterruptedException) {
        }
        val ok = MediaWatcher.connected
        Log.i(TAG, "notification listener granted=$ok")
        return ok
    }

    private fun createChannel() {
        if (Build.VERSION.SDK_INT < 26) return
        val nm = getSystemService(NotificationManager::class.java)
        val ch = NotificationChannel(CH_ID, "CarKey 推送", NotificationManager.IMPORTANCE_LOW)
        nm.createNotificationChannel(ch)
    }

    private fun notification(text: String): Notification {
        val b = if (Build.VERSION.SDK_INT >= 26)
            Notification.Builder(this, CH_ID)
        else @Suppress("DEPRECATION") Notification.Builder(this)
        return b.setContentTitle("CarKey 车况推送")
            .setContentText(text)
            .setSmallIcon(android.R.drawable.stat_sys_data_bluetooth)
            .setOngoing(true)
            .build()
    }

    private fun updateNotification(text: String) {
        runCatching {
            getSystemService(NotificationManager::class.java).notify(NOTI_ID, notification(text))
        }
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        alive = true
        KeepAlarm.schedule(this)      /* 服务每次被拉起都把 60 秒看护链续上 */
        return START_STICKY
    }

    override fun onDestroy() {
        alive = false
        Logs.w("app", "service onDestroy")
        adb = null
        scope.cancel()
        runCatching { ble.stop() }
        runCatching { reader.disconnect() }
        super.onDestroy()
    }

    override fun onBind(intent: Intent?): IBinder? = null
}
