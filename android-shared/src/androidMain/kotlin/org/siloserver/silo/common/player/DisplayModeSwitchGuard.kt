package org.siloserver.silo.common.player

import android.os.SystemClock
import android.util.Log
import android.view.KeyEvent
import org.siloserver.silo.common.BuildConfig

/**
 * On a Fire TV Cube with an AV receiver, a Pause arrived about half a second
 * after switching display modes. Only the dedicated Pause key is suppressed: a
 * remote's Play/Pause toggle passes through. The key's input source is logged
 * but not required, because requiring SOURCE_HDMI let every one of these
 * pauses through on that device.
 */
object DisplayModeSwitchGuard {
    private const val LOG_TAG = "SiloModeSwitchGuard"

    /** How long after a mode switch a media-key pause is treated as noise. */
    const val SETTLE_WINDOW_MS = 3_000L

    @Volatile
    private var lastSwitchAtMs: Long? = null

    private var soloPlaybackActive = false

    /** Called on the main thread when the TV installs or releases its key handler. */
    fun setSoloPlaybackActive(active: Boolean) {
        soloPlaybackActive = active
        lastSwitchAtMs = null
    }

    /** Records a switch only while the solo player owns the remote. */
    fun markSwitched(nowMs: Long = SystemClock.elapsedRealtime()) {
        if (soloPlaybackActive) lastSwitchAtMs = nowMs
    }

    fun isSettling(nowMs: Long = SystemClock.elapsedRealtime()): Boolean {
        val at = lastSwitchAtMs ?: return false
        return nowMs - at in 0 until SETTLE_WINDOW_MS
    }

    /**
     * [playWhenReady] rather than isPlaying: the same mode switch makes the
     * player rebuffer, and a pause landing then still stops the start.
     * A controller package identifies the session route. Window events have none.
     */
    fun shouldIgnorePauseKey(
        event: KeyEvent,
        playWhenReady: Boolean,
        controllerPackage: String? = null,
        nowMs: Long = SystemClock.elapsedRealtime(),
    ): Boolean {
        if (!soloPlaybackActive) return false
        val key = event.keyCode
        if (key != KeyEvent.KEYCODE_MEDIA_PAUSE && key != KeyEvent.KEYCODE_MEDIA_PLAY_PAUSE) return false

        val settling = isSettling(nowMs)
        val ignore = settling && playWhenReady && key == KeyEvent.KEYCODE_MEDIA_PAUSE

        // Debug builds also record presses outside the window for remote comparisons.
        if (event.action == KeyEvent.ACTION_DOWN && event.repeatCount == 0) {
            if (BuildConfig.DEBUG) {
                val route = controllerPackage?.let { "session, from=$it" } ?: "window"
                Log.i(
                    LOG_TAG,
                    "$route, key=${KeyEvent.keyCodeToString(key)}, source=0x${event.source.toString(16)}, " +
                        "deviceId=${event.deviceId}, scanCode=${event.scanCode}, " +
                        "settling=$settling, playWhenReady=$playWhenReady, ignored=$ignore",
                )
            } else if (ignore) {
                Log.i(LOG_TAG, "Ignored media pause during display mode switch, source=0x${event.source.toString(16)}")
            }
        }
        return ignore
    }
}
