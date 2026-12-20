package com.paulfruitful.screenguard.accessibility

import android.app.ActivityManager
import android.content.Context
import android.media.AudioAttributes
import android.media.AudioFocusRequest
import android.media.AudioManager
import android.os.Build
import android.os.SystemClock
import android.view.KeyEvent
import com.paulfruitful.screenguard.protection.ProtectedAppPolicy
import java.util.concurrent.CopyOnWriteArraySet

/**
 * Blocks Picture-in-Picture (PiP) and background media playback whenever Accessibility is
 * disconnected (until Accessibility is back on) or when an explicit PiP intervention fires.
 *
 * Strategy:
 * 1. Steal audio focus (`AUDIOFOCUS_GAIN`) and dispatch `KEYCODE_MEDIA_PAUSE` while media is
 *    active so browser/video PiP players pause immediately even when Settings is open.
 * 2. Terminate background processes of recently used non-Settings / browser / social apps
 *    using `ActivityManager.killBackgroundProcesses`.
 * 3. Paired with the opaque full-screen `TYPE_APPLICATION_OVERLAY` across every non-Settings
 *    app, any PiP video is visually covered and paused until Accessibility is re-enabled.
 */
object PipAndMediaBlocker {

    private const val MIN_MEDIA_PAUSE_INTERVAL_MS = 1_200L
    private const val SELF_PACKAGE = "com.paulfruitful.screenguard"

    private val recentTargetPackages = CopyOnWriteArraySet<String>()
    private val focusLock = Any()

    @Volatile
    private var lastMediaPauseAtMs: Long = 0L

    @Volatile
    private var heldFocusRequest: Any? = null

    @Volatile
    private var legacyFocusListener: AudioManager.OnAudioFocusChangeListener? = null

    fun recordRecentApp(packageName: String?) {
        val pkg = packageName?.trim().orEmpty()
        if (pkg.isEmpty() ||
            pkg == "None" ||
            pkg == SELF_PACKAGE ||
            ActiveWindowResolver.isLauncherPackage(pkg) ||
            ActiveWindowResolver.isTransientSystemOverlay(pkg) ||
            ForegroundSettingsDetector.isAllowedDuringReconnect(pkg)
        ) {
            return
        }
        recentTargetPackages.add(pkg)
        if (recentTargetPackages.size > 16) {
            val first = recentTargetPackages.firstOrNull()
            if (first != null) recentTargetPackages.remove(first)
        }
    }

    fun enforceBlockedWhileDisconnected(
        context: Context,
        activeForegroundPkg: String? = null,
        killRecentApps: Boolean = true
    ) {
        val appCtx = context.applicationContext
        pauseActiveMediaAndPip(appCtx)
        if (killRecentApps) {
            killCandidatePipPackages(appCtx, activeForegroundPkg)
        }
    }

    fun pauseActiveMediaAndPip(context: Context) {
        try {
            val am = context.getSystemService(Context.AUDIO_SERVICE) as? AudioManager ?: return
            if (am.mode != AudioManager.MODE_NORMAL) return
            if (!am.isMusicActive) return

            val now = SystemClock.elapsedRealtime()
            if (now - lastMediaPauseAtMs < MIN_MEDIA_PAUSE_INTERVAL_MS) return
            lastMediaPauseAtMs = now

            requestBlockingAudioFocus(am)

            val downTime = SystemClock.uptimeMillis()
            am.dispatchMediaKeyEvent(KeyEvent(downTime, downTime, KeyEvent.ACTION_DOWN, KeyEvent.KEYCODE_MEDIA_PAUSE, 0))
            am.dispatchMediaKeyEvent(KeyEvent(downTime, downTime, KeyEvent.ACTION_UP, KeyEvent.KEYCODE_MEDIA_PAUSE, 0))
        } catch (_: Exception) {
        }
    }

    fun killCandidatePipPackages(context: Context, activeForegroundPkg: String? = null) {
        try {
            val am = context.getSystemService(Context.ACTIVITY_SERVICE) as? ActivityManager ?: return
            val candidates = LinkedHashSet<String>()
            candidates.addAll(recentTargetPackages)
            candidates.addAll(ProtectedAppPolicy.getInstalledBrowserPackages(context))
            for (pkg in candidates) {
                if (pkg.isBlank() || pkg == SELF_PACKAGE) continue
                if (ForegroundSettingsDetector.isAllowedDuringReconnect(pkg)) continue
                if (!activeForegroundPkg.isNullOrBlank() && pkg.equals(activeForegroundPkg, ignoreCase = true)) {
                    // Skip killing only if it's currently the foreground settings/self screen
                    if (ForegroundSettingsDetector.isAllowedDuringReconnect(pkg)) continue
                }
                try {
                    am.killBackgroundProcesses(pkg)
                } catch (_: Exception) {
                }
            }
        } catch (_: Exception) {
        }
    }

    private fun requestBlockingAudioFocus(am: AudioManager) {
        synchronized(focusLock) {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                val existing = heldFocusRequest as? AudioFocusRequest
                if (existing != null) {
                    am.requestAudioFocus(existing)
                    return
                }
                val attrs = AudioAttributes.Builder()
                    .setUsage(AudioAttributes.USAGE_MEDIA)
                    .setContentType(AudioAttributes.CONTENT_TYPE_MOVIE)
                    .build()
                val req = AudioFocusRequest.Builder(AudioManager.AUDIOFOCUS_GAIN)
                    .setAudioAttributes(attrs)
                    .setWillPauseWhenDucked(true)
                    .setAcceptsDelayedFocusGain(false)
                    .setOnAudioFocusChangeListener { }
                    .build()
                heldFocusRequest = req
                am.requestAudioFocus(req)
            } else {
                val listener = legacyFocusListener ?: AudioManager.OnAudioFocusChangeListener { }.also {
                    legacyFocusListener = it
                }
                @Suppress("DEPRECATION")
                am.requestAudioFocus(listener, AudioManager.STREAM_MUSIC, AudioManager.AUDIOFOCUS_GAIN)
            }
        }
    }

    fun releaseAudioFocus(context: Context) {
        synchronized(focusLock) {
            try {
                val am = context.getSystemService(Context.AUDIO_SERVICE) as? AudioManager ?: return
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                    val req = heldFocusRequest as? AudioFocusRequest
                    if (req != null) {
                        am.abandonAudioFocusRequest(req)
                    }
                    heldFocusRequest = null
                } else {
                    val listener = legacyFocusListener
                    if (listener != null) {
                        @Suppress("DEPRECATION")
                        am.abandonAudioFocus(listener)
                    }
                    legacyFocusListener = null
                }
            } catch (_: Exception) {
            }
        }
    }
}
