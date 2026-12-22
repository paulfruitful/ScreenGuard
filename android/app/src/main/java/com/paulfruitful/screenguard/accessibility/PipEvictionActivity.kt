package com.paulfruitful.screenguard.accessibility

import android.app.Activity
import android.app.PictureInPictureParams
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.content.res.Configuration
import android.graphics.Color
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.util.Rational
import android.view.View

/**
 * Ephemeral internal Activity used as Stage 2 of [PipDismissController] to evict stubborn
 * third-party Picture-in-Picture (PiP) windows.
 *
 * Android's WindowManager enforces at most ONE pinned PiP task (`WINDOWING_MODE_PINNED`)
 * system-wide. When this blank dark Activity enters PiP mode for ~180 ms and immediately
 * calls [finishAndRemoveTask], Android forcibly evicts any offending app's PiP window out
 * of pinned mode so it disappears completely and its background process can be killed.
 */
class PipEvictionActivity : Activity() {

    private val mainHandler = Handler(Looper.getMainLooper())
    private var pipRequested = false
    private var finished = false

    private val safetyFinishRunnable = Runnable {
        finishCleanly()
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val blankView = View(this).apply {
            setBackgroundColor(Color.parseColor("#0B1220"))
        }
        setContentView(blankView)
        // Safety deadline so this helper Activity can never linger on screen.
        mainHandler.postDelayed(safetyFinishRunnable, 900L)
    }

    override fun onResume() {
        super.onResume()
        if (pipRequested || finished) return
        pipRequested = true

        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O &&
            packageManager.hasSystemFeature(PackageManager.FEATURE_PICTURE_IN_PICTURE)
        ) {
            mainHandler.postDelayed({
                if (finished || isFinishing || isDestroyed) return@postDelayed
                try {
                    val params = PictureInPictureParams.Builder()
                        .setAspectRatio(Rational(1, 1))
                        .build()
                    val entered = enterPictureInPictureMode(params)
                    if (!entered) {
                        finishCleanly()
                    }
                } catch (_: Exception) {
                    finishCleanly()
                }
            }, 60L)
        } else {
            finishCleanly()
        }
    }

    @Deprecated("Deprecated in Java")
    override fun onPictureInPictureModeChanged(
        isInPictureInPictureMode: Boolean,
        newConfig: Configuration?
    ) {
        @Suppress("DEPRECATION")
        super.onPictureInPictureModeChanged(isInPictureInPictureMode, newConfig)
        if (isInPictureInPictureMode) {
            // Android has now evicted any previous third-party PiP window; close immediately.
            mainHandler.postDelayed({
                finishCleanly()
            }, 160L)
        }
    }

    override fun onDestroy() {
        mainHandler.removeCallbacksAndMessages(null)
        super.onDestroy()
    }

    private fun finishCleanly() {
        if (finished) return
        finished = true
        mainHandler.removeCallbacksAndMessages(null)
        try {
            finishAndRemoveTask()
        } catch (_: Exception) {
            try {
                finish()
            } catch (_: Exception) {
            }
        }
        try {
            @Suppress("DEPRECATION")
            overridePendingTransition(0, 0)
        } catch (_: Exception) {
        }
    }

    companion object {
        fun launch(context: Context): Boolean {
            if (Build.VERSION.SDK_INT < Build.VERSION_CODES.O) return false
            return try {
                val intent = Intent(context, PipEvictionActivity::class.java).apply {
                    addFlags(
                        Intent.FLAG_ACTIVITY_NEW_TASK or
                            Intent.FLAG_ACTIVITY_NO_ANIMATION or
                            Intent.FLAG_ACTIVITY_EXCLUDE_FROM_RECENTS
                    )
                }
                context.startActivity(intent)
                true
            } catch (_: Exception) {
                false
            }
        }
    }
}
