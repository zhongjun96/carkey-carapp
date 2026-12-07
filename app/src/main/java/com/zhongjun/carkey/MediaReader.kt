package com.zhongjun.carkey

import android.content.Context
import android.media.MediaMetadata
import android.media.session.MediaController
import android.media.session.MediaSessionManager
import android.media.session.PlaybackState
import android.util.Log

/**
 * 读车机媒体中心（com.byd.mediacenter）的当前播放信息。
 *
 * 只能通过 MediaSessionManager.getActiveSessions(listener) 读，
 * 所以必须先拿到通知使用权（MediaWatcher + ADB allow_listener）。
 */
class MediaReader(private val ctx: Context) {

    companion object {
        private const val TAG = "CarKeyApp.Media"
        private const val BYD_PKG = "com.byd.mediacenter"

    }

    data class Snap(
        val playing: Boolean,
        val posSec: Int,
        val durSec: Int,
        val title: String,
        val artist: String,
    )

    private val msm =
        ctx.getSystemService(Context.MEDIA_SESSION_SERVICE) as MediaSessionManager

    fun read(): Snap? {
        val sessions = try {
            msm.getActiveSessions(MediaWatcher.component(ctx))
        } catch (e: SecurityException) {
            Log.w(TAG, "no notification access: ${e.message}")
            return null
        } catch (e: Throwable) {
            Log.w(TAG, "getActiveSessions: ${e.message}")
            return null
        }
        if (sessions.isEmpty()) return null

        val c: MediaController =
            sessions.firstOrNull { it.packageName == BYD_PKG }
                ?: sessions.firstOrNull { !it.metadata?.getString(MediaMetadata.METADATA_KEY_TITLE).isNullOrBlank() }
                ?: sessions.first()

        val md = c.metadata ?: return null
        val title = md.getString(MediaMetadata.METADATA_KEY_TITLE).orEmpty()
        val artist = md.getString(MediaMetadata.METADATA_KEY_ARTIST).orEmpty()
        val durMs = md.getLong(MediaMetadata.METADATA_KEY_DURATION)

        val st = c.playbackState
        val playing = st?.state == PlaybackState.STATE_PLAYING
        var posMs = st?.position ?: 0L
        if (playing && st != null) {
            val el = android.os.SystemClock.elapsedRealtime() - st.lastPositionUpdateTime
            if (el in 0..10_000) posMs += el
        }
        if (posMs < 0) posMs = 0

        if (title.isBlank()) return null

        return Snap(
            playing = playing,
            posSec = (posMs / 1000).toInt(),
            durSec = if (durMs > 0) (durMs / 1000).toInt() else 0,
            title = title,
            artist = artist,
        )
    }
}
