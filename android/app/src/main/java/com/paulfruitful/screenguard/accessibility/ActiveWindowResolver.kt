package com.paulfruitful.screenguard.accessibility

import android.accessibilityservice.AccessibilityService
import android.content.Context
import android.content.pm.PackageManager
import android.graphics.Rect
import android.os.Build
import android.view.accessibility.AccessibilityEvent
import android.view.accessibility.AccessibilityNodeInfo
import android.view.accessibility.AccessibilityWindowInfo
import java.util.concurrent.ConcurrentHashMap

data class ResolvedWindowContext(
    val packageName: String,
    val appLabel: String,
    val windowId: Int,
    val isPasswordOrSensitiveInputActive: Boolean
)

/**
 * Resolves the active foreground application window while enforcing privacy rules:
 * - Never reads or logs text values from editable inputs or password fields.
 * - Flags when a password field has input focus so screenshot capture is skipped.
 * - Ignores transient system UI overlays (`com.android.systemui`, `miui.systemui.plugin`, IMEs),
 *   Picture-in-Picture overlays, and inactive background windows.
 */
object ActiveWindowResolver {
    private val labelCache = ConcurrentHashMap<String, String>()
    private const val SELF_PACKAGE = "com.paulfruitful.screenguard"

    fun isSelfOverlayEvent(event: AccessibilityEvent?): Boolean {
        if (event == null) return false
        val pkg = event.packageName?.toString() ?: return false
        if (pkg != SELF_PACKAGE) return false
        val cls = event.className?.toString() ?: ""
        // Only MainActivity represents the actual Screen Guard React Native application activity;
        // any FrameLayout/TextView/View event from SELF_PACKAGE is our own protective overlay.
        return !cls.contains("MainActivity", ignoreCase = true)
    }

    private val IGNORED_TRANSIENT_PACKAGES = setOf(
        "com.android.systemui",
        "com.android.keyguard",
        "com.miui.aod",
        "com.miui.keyguard",
        "com.samsung.android.app.aodservice",
        "com.samsung.android.keyguard",
        "com.coloros.keyguard",
        "com.oplus.keyguard",
        "miui.systemui.plugin",
        "com.miui.systemui.plugin",
        "android",
        "com.google.android.inputmethod.latin",
        "com.samsung.android.honeyboard",
        "com.sec.android.inputmethod",
        "com.miui.securityinputmethod",
        "com.mi.globalminusscreen",
        "com.mi.appfinder",
        "com.miui.screenrecorder",
        "com.miui.screenshot",
        "com.xiaomi.screenshot",
        "com.miui.extraphoto",
        "com.miui.notification",
        "com.miui.contentextension",
        "com.miui.accessibility",
        "com.xiaomi.mirror",
        "com.miui.mishare.connectivity",
        "com.samsung.android.app.smartcapture",
        "com.sec.android.app.screenshot",
        "com.oplus.screenshot",
        "com.coloros.screenshot",
        "com.oneplus.screenshot",
        "com.vivo.screenshot",
        "com.bbk.screenshot",
        "com.huawei.screenshot",
        "com.hihonor.screenshot",
        "com.transsion.screenshot",
        "com.motorola.screenshot",
        "com.asus.screenshot",
        "com.android.permissioncontroller",
        "com.google.android.permissioncontroller",
        "com.xiaomi.bluetooth",
        "com.android.bluetooth",
        "com.miui.misound",
        "com.miui.audiomonitor",
        "com.xiaomi.barrage",
        "com.xiaomi.continuity.sdkapp",
        "com.miui.miservice",
        "com.miui.thirdappassistant",
        "com.miui.Freeform",
        "com.miui.freeform",
        "com.miui.touchassistant"
    )

    private val LAUNCHER_PACKAGES = setOf(
        "com.miui.home",
        "com.sec.android.app.launcher",
        "com.google.android.apps.nexuslauncher",
        "com.android.launcher3"
    )

    fun isLauncherPackage(packageName: String?): Boolean {
        if (packageName.isNullOrBlank()) return false
        if (LAUNCHER_PACKAGES.contains(packageName)) return true
        return packageName.contains("launcher", ignoreCase = true)
    }

    fun isTransientSystemOverlay(packageName: String?): Boolean {
        if (packageName.isNullOrBlank()) return true
        if (IGNORED_TRANSIENT_PACKAGES.contains(packageName)) return true
        val lower = packageName.lowercase()
        return lower.contains("systemui") ||
            lower.contains("inputmethod") ||
            lower.contains("keyboard") ||
            lower.contains("screenrecorder") ||
            lower.contains("screenshot") ||
            lower.contains("smartcapture") ||
            lower.contains("screencapture") ||
            lower.contains("screen_capture") ||
            lower.contains("screen.capture") ||
            lower.contains("longshot") ||
            lower.contains("scrollshot") ||
            lower.contains("bluetooth") ||
            lower.contains("misound") ||
            lower.contains("audiomonitor") ||
            lower.contains("earphone") ||
            lower.contains("headset") ||
            lower.endsWith(".overlay")
    }

    fun isTransientSystemClassName(className: String?): Boolean {
        if (className.isNullOrBlank()) return false
        val lower = className.lowercase()
        return lower.contains("screenshot") ||
            lower.contains("smartcapture") ||
            lower.contains("screencapture") ||
            lower.contains("volumedialog") ||
            lower.contains("globalactions") ||
            lower.contains("powermenu") ||
            lower == "android.widget.toast" ||
            lower.endsWith(".toast") ||
            lower.contains("toast\$tn")
    }

    @Volatile
    private var lastKnownPasswordFocused: Boolean = false

    /**
     * Ultra-fast (< 0.05 ms) main-thread resolution that reads ONLY fields already inside the
     * [AccessibilityEvent] parcel without making any synchronous Binder IPC calls (`service.windows`
     * or `window.root`). Prevents main-thread ANRs and 5000ms AccessibilityInteractionClient stalls.
     */
    fun resolveFastFromEventInline(
        context: Context,
        event: AccessibilityEvent,
        fallbackPackage: String,
        fallbackWindowId: Int
    ): ResolvedWindowContext {
        if (event.isPassword) {
            lastKnownPasswordFocused = true
            val pkg = event.packageName?.toString()?.takeIf { !isTransientSystemOverlay(it) } ?: fallbackPackage
            return ResolvedWindowContext(
                packageName = pkg,
                appLabel = getAppLabel(context, pkg),
                windowId = event.windowId.takeIf { it >= 0 } ?: fallbackWindowId,
                isPasswordOrSensitiveInputActive = true
            )
        } else if (event.eventType == AccessibilityEvent.TYPE_VIEW_FOCUSED ||
            event.eventType == AccessibilityEvent.TYPE_WINDOW_STATE_CHANGED
        ) {
            lastKnownPasswordFocused = false
        }
        val eventPkg = event.packageName?.toString()
        val eventCls = event.className?.toString()
        if (eventPkg.isNullOrBlank() ||
            isTransientSystemOverlay(eventPkg) ||
            isTransientSystemClassName(eventCls) ||
            isSelfOverlayEvent(event)
        ) {
            return ResolvedWindowContext(
                packageName = fallbackPackage,
                appLabel = getAppLabel(context, fallbackPackage),
                windowId = fallbackWindowId,
                isPasswordOrSensitiveInputActive = false
            )
        }
        val isSelfMainActivity = eventPkg == SELF_PACKAGE &&
            event.eventType == AccessibilityEvent.TYPE_WINDOW_STATE_CHANGED &&
            (eventCls?.contains("MainActivity", ignoreCase = true) == true)

        val hasRealFallbackApp = fallbackPackage.isNotBlank() &&
            fallbackPackage != "None" &&
            !isLauncherPackage(fallbackPackage)

        // Prevent background Xiaomi launcher (`com.miui.home`), Google Discover minus-one pane,
        // or transient floating overlays/toasts firing TYPE_WINDOW_CONTENT_CHANGED from hijacking
        // foreground state and dismissing an active Protective Shield!
        val canSwitchToEventPkg = when {
            eventPkg == fallbackPackage -> true
            eventPkg == SELF_PACKAGE -> isSelfMainActivity
            isLauncherPackage(eventPkg) -> event.eventType == AccessibilityEvent.TYPE_WINDOW_STATE_CHANGED
            eventPkg == "com.google.android.googlequicksearchbox" -> false
            hasRealFallbackApp -> event.eventType == AccessibilityEvent.TYPE_WINDOW_STATE_CHANGED
            else -> true
        }

        val resolvedPkg = if (canSwitchToEventPkg) {
            eventPkg
        } else {
            fallbackPackage
        }
        val resolvedWinId = if (event.windowId >= 0 && eventPkg == resolvedPkg) {
            event.windowId
        } else {
            fallbackWindowId
        }
        return ResolvedWindowContext(
            packageName = resolvedPkg,
            appLabel = getAppLabel(context, resolvedPkg),
            windowId = resolvedWinId,
            isPasswordOrSensitiveInputActive = lastKnownPasswordFocused
        )
    }

    /**
     * Non-blocking (< 0.3 ms) window ID & package resolution.
     *
     * CRITICAL FIX: Never calls `win.root`, `service.rootInActiveWindow`, or `root.findFocus()`,
     * because those invoke `AccessibilityInteractionClient.waitForResultTimedLocked(5000ms)` and
     * block for 5,000-20,000 ms whenever X/Twitter or Instagram is playing a 60fps video!
     * Instead, reads only the in-parcel `AccessibilityWindowInfo.id`, `type`, `isActive`,
     * `isFocused`, and `boundsInScreen` metadata.
     */
    fun resolve(
        service: AccessibilityService,
        event: AccessibilityEvent?,
        fallbackPackage: String,
        fallbackWindowId: Int
    ): ResolvedWindowContext {
        if (event != null) {
            return resolveFastFromEventInline(service, event, fallbackPackage, fallbackWindowId)
        }

        var candidateWindowId: Int = fallbackWindowId
        try {
            val windows = service.windows
            if (!windows.isNullOrEmpty()) {
                val activeAppWindows = windows.filter { win ->
                    val isPip = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                        win.isInPictureInPictureMode
                    } else {
                        false
                    }
                    win.type == AccessibilityWindowInfo.TYPE_APPLICATION &&
                        win.isActive &&
                        !isPip
                }

                val primaryWindow = activeAppWindows
                    .sortedWith(
                        compareByDescending<AccessibilityWindowInfo> { it.isFocused }
                            .thenByDescending { win ->
                                val r = Rect()
                                win.getBoundsInScreen(r)
                                r.width().toLong() * r.height().toLong()
                            }
                    )
                    .firstOrNull()

                if (primaryWindow != null && primaryWindow.id >= 0) {
                    candidateWindowId = primaryWindow.id
                }
            }
        } catch (_: Exception) {
        }

        val finalPackage = if (fallbackPackage.isNotBlank() && fallbackPackage != "None") {
            fallbackPackage
        } else if (candidateWindowId >= 0) {
            "active_window_$candidateWindowId"
        } else {
            "None"
        }

        return ResolvedWindowContext(
            packageName = finalPackage,
            appLabel = getAppLabel(service, finalPackage),
            windowId = candidateWindowId,
            isPasswordOrSensitiveInputActive = lastKnownPasswordFocused
        )
    }

    private fun isPasswordInputFocused(root: AccessibilityNodeInfo): Boolean {
        return try {
            val inputFocused = root.findFocus(AccessibilityNodeInfo.FOCUS_INPUT)
            inputFocused?.isPassword == true
        } catch (_: Exception) {
            false
        }
    }

    fun getAppLabel(context: Context, packageName: String): String {
        if (packageName.isBlank() || packageName == "None" || packageName == "none") {
            return "No active window"
        }
        labelCache[packageName]?.let { return it }
        return try {
            val pm = context.packageManager
            val appInfo = pm.getApplicationInfo(packageName, 0)
            val label = pm.getApplicationLabel(appInfo).toString()
            if (label.isNotBlank()) {
                labelCache[packageName] = label
                label
            } else {
                packageName
            }
        } catch (_: PackageManager.NameNotFoundException) {
            packageName
        } catch (_: Exception) {
            packageName
        }
    }

    fun hasPictureInPictureWindow(service: AccessibilityService): Boolean {
        return getPictureInPictureWindowBounds(service).isNotEmpty()
    }

    /**
     * Pure geometry check for floating Picture-in-Picture / mini-player application windows
     * (including OEM/MIUI/HyperOS PiP or freeform video overlays that may not always set
     * `AccessibilityWindowInfo.isInPictureInPictureMode`).
     *
     * Accepts windows covering 3%..48% of the screen area with at least 120x120 px and not
     * spanning nearly full width + full height.
     */
    fun isFloatingPipLikeWindow(
        bounds: Rect,
        screenWidth: Int,
        screenHeight: Int
    ): Boolean = isFloatingPipLikeWindow(
        windowWidth = bounds.width(),
        windowHeight = bounds.height(),
        screenWidth = screenWidth,
        screenHeight = screenHeight
    )

    fun isFloatingPipLikeWindow(
        windowWidth: Int,
        windowHeight: Int,
        screenWidth: Int,
        screenHeight: Int
    ): Boolean {
        if (screenWidth <= 0 || screenHeight <= 0) return false
        if (windowWidth < 120 || windowHeight < 120) return false
        val screenArea = screenWidth.toLong() * screenHeight.toLong()
        if (screenArea <= 0L) return false
        val areaRatio = (windowWidth.toLong() * windowHeight.toLong()).toFloat() / screenArea.toFloat()
        val widthRatio = windowWidth.toFloat() / screenWidth.toFloat()
        val heightRatio = windowHeight.toFloat() / screenHeight.toFloat()
        // Exclude full-screen apps, split-screen halves (>= 48% area), and thin banners/bars
        return areaRatio in 0.03f..0.48f &&
            widthRatio <= 0.80f &&
            heightRatio <= 0.60f
    }

    /**
     * Returns exact screen-space [Rect] bounds of all active Picture-in-Picture (and OEM
     * floating PiP-sized) application windows so [com.paulfruitful.screenguard.capture.ScreenshotProcessor]
     * can extract native-resolution 224x224 crops of the PiP video directly.
     */
    fun getPictureInPictureWindowBounds(service: AccessibilityService): List<Rect> {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.O) return emptyList()
        return try {
            val windows = service.windows ?: return emptyList()
            val dm = service.resources?.displayMetrics
            val screenW = dm?.widthPixels ?: 0
            val screenH = dm?.heightPixels ?: 0
            val result = mutableListOf<Rect>()
            for (win in windows) {
                if (win.type != AccessibilityWindowInfo.TYPE_APPLICATION) continue
                val r = Rect()
                win.getBoundsInScreen(r)
                if (r.width() < 80 || r.height() < 80) continue

                val isExplicitPip = win.isInPictureInPictureMode
                val isFloatingPip = !isExplicitPip &&
                    screenW > 0 &&
                    screenH > 0 &&
                    isFloatingPipLikeWindow(r, screenW, screenH)

                if (isExplicitPip || isFloatingPip) {
                    // Skip our own app window if somehow floating
                    val pkg = try {
                        win.title?.toString()?.lowercase().orEmpty()
                    } catch (_: Exception) {
                        ""
                    }
                    if (pkg.contains("screen guard")) continue
                    result.add(r)
                    if (result.size >= 3) break
                }
            }
            result
        } catch (_: Exception) {
            emptyList()
        }
    }

    fun getPictureInPicturePackageNames(service: AccessibilityService): Set<String> {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.O) return emptySet()
        return try {
            val result = LinkedHashSet<String>()
            val windows = service.windows ?: return emptySet()
            val dm = service.resources?.displayMetrics
            val screenW = dm?.widthPixels ?: 0
            val screenH = dm?.heightPixels ?: 0
            for (win in windows) {
                if (win.type != AccessibilityWindowInfo.TYPE_APPLICATION) continue
                val r = Rect()
                win.getBoundsInScreen(r)
                val isPip = win.isInPictureInPictureMode ||
                    (screenW > 0 && screenH > 0 && isFloatingPipLikeWindow(r, screenW, screenH))
                if (isPip) {
                    val pkg = try {
                        win.root?.packageName?.toString()?.trim()
                    } catch (_: Exception) {
                        null
                    }
                    if (!pkg.isNullOrEmpty() && pkg != SELF_PACKAGE && !isTransientSystemOverlay(pkg)) {
                        result.add(pkg)
                    }
                }
            }
            result
        } catch (_: Exception) {
            emptySet()
        }
    }
}
