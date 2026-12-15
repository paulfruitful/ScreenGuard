package com.paulfruitful.screenguard

import android.Manifest
import android.content.pm.PackageManager
import android.graphics.Color
import android.os.Build
import android.os.Bundle
import androidx.core.app.ActivityCompat
import androidx.core.content.ContextCompat
import androidx.core.view.WindowInsetsControllerCompat
import com.facebook.react.ReactActivity
import com.facebook.react.ReactActivityDelegate
import com.facebook.react.defaults.DefaultNewArchitectureEntryPoint.fabricEnabled
import com.facebook.react.defaults.DefaultReactActivityDelegate
import com.paulfruitful.screenguard.accessibility.AccessibilityDisconnectAlertManager
import com.paulfruitful.screenguard.accessibility.ProtectionHealthJobService

class MainActivity : ReactActivity() {

    override fun getMainComponentName(): String = "ScreenGuard"

    override fun createReactActivityDelegate(): ReactActivityDelegate =
        DefaultReactActivityDelegate(this, mainComponentName, fabricEnabled)

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        configureSystemBars()
        requestNotificationPermissionIfNeeded()
        ProtectionHealthJobService.ensurePeriodicScheduled(applicationContext)
    }

    override fun onResume() {
        super.onResume()
        AccessibilityDisconnectAlertManager.checkAndAlertIfDisconnected(applicationContext)
    }

    private fun configureSystemBars() {
        val win = window ?: return
        try {
            @Suppress("DEPRECATION")
            win.statusBarColor = Color.parseColor("#121820")
            @Suppress("DEPRECATION")
            win.navigationBarColor = Color.parseColor("#121820")
            val controller = WindowInsetsControllerCompat(win, win.decorView)
            controller.isAppearanceLightStatusBars = false
            controller.isAppearanceLightNavigationBars = false
        } catch (_: Exception) {
        }
    }

    private fun requestNotificationPermissionIfNeeded() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            val granted = ContextCompat.checkSelfPermission(
                this,
                Manifest.permission.POST_NOTIFICATIONS
            ) == PackageManager.PERMISSION_GRANTED
            if (!granted) {
                ActivityCompat.requestPermissions(
                    this,
                    arrayOf(Manifest.permission.POST_NOTIFICATIONS),
                    2001
                )
            }
        }
    }
}
