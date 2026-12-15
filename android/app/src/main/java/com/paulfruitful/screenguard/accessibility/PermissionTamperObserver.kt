package com.paulfruitful.screenguard.accessibility

import android.app.AppOpsManager
import android.content.Context
import android.database.ContentObserver
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.provider.Settings

/**
 * Lightweight, Play-Protect-safe observer that reacts immediately when the user or OS
 * changes Accessibility Service enablement or Display Over Other Apps (`OPSTR_SYSTEM_ALERT_WINDOW`)
 * in Android Settings.
 */
object PermissionTamperObserver {

    private val lock = Any()
    private var started = false
    private var appContext: Context? = null
    private var settingsObserver: ContentObserver? = null
    private var appOpsListener: AppOpsManager.OnOpChangedListener? = null

    fun start(context: Context) {
        val appCtx = context.applicationContext
        synchronized(lock) {
            if (started) return
            started = true
            appContext = appCtx
        }

        try {
            val observer = object : ContentObserver(Handler(Looper.getMainLooper())) {
                override fun onChange(selfChange: Boolean) {
                    super.onChange(selfChange)
                    AccessibilityDisconnectAlertManager.checkAndAlertIfDisconnected(
                        context = appCtx,
                        forceImmediate = true
                    )
                }
            }
            settingsObserver = observer
            appCtx.contentResolver.registerContentObserver(
                Settings.Secure.getUriFor(Settings.Secure.ENABLED_ACCESSIBILITY_SERVICES),
                false,
                observer
            )
            appCtx.contentResolver.registerContentObserver(
                Settings.Secure.getUriFor(Settings.Secure.ACCESSIBILITY_ENABLED),
                false,
                observer
            )
        } catch (_: Exception) {
        }

        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.KITKAT) {
            try {
                val appOps = appCtx.getSystemService(Context.APP_OPS_SERVICE) as? AppOpsManager
                if (appOps != null) {
                    val listener = AppOpsManager.OnOpChangedListener { op, packageName ->
                        if (op == AppOpsManager.OPSTR_SYSTEM_ALERT_WINDOW &&
                            (packageName == null || packageName == appCtx.packageName)
                        ) {
                            AccessibilityDisconnectAlertManager.checkAndAlertIfDisconnected(
                                context = appCtx,
                                forceImmediate = true
                            )
                        }
                    }
                    appOpsListener = listener
                    appOps.startWatchingMode(
                        AppOpsManager.OPSTR_SYSTEM_ALERT_WINDOW,
                        appCtx.packageName,
                        listener
                    )
                }
            } catch (_: Exception) {
            }
        }
    }
}
