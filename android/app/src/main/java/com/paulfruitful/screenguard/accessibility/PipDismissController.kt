package com.paulfruitful.screenguard.accessibility

import android.accessibilityservice.AccessibilityService
import android.accessibilityservice.GestureDescription
import android.app.ActivityManager
import android.content.Context
import android.content.Intent
import android.graphics.Path
import android.graphics.Rect
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.util.Log
import android.view.accessibility.AccessibilityNodeInfo
import android.view.accessibility.AccessibilityWindowInfo
import com.paulfruitful.screenguard.protection.OverlayController
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withTimeoutOrNull
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.coroutines.resume

data class PipDragEndpoints(
    val startX: Float,
    val startY: Float,
    val endX: Float,
    val endY: Float
)

data class PipTapPoint(
    val x: Float,
    val y: Float
)

/**
 * Multi-stage Picture-in-Picture (PiP) & floating-video terminator.
 *
 * Why a dedicated PiP dismissal controller is required on Android:
 * - `GLOBAL_ACTION_BACK` and `GLOBAL_ACTION_HOME` do NOT close a pinned PiP window.
 * - `ActivityManager.killBackgroundProcesses()` is ignored by Android while an app owns a
 *   visible PiP Activity (pinned activities have visible/foreground LRU importance).
 *
 * Strategy (executed behind our 100% opaque Protective Shield so the user never sees a frame):
 * - **Stage 1A:** Temporarily enable `FLAG_NOT_TOUCHABLE` (alpha remains `1.0`), tap the PiP
 *   window to reveal Android SystemUI's PiP menu, and click any Close/Dismiss accessibility node.
 * - **Stage 1B:** Drag the PiP window smoothly to Android's bottom-center dismiss target
 *   `(0.50 W, 0.89 H)` via [AccessibilityService.dispatchGesture].
 * - **Stage 1C:** Tap PiP center + tap the top-right corner `X` close icon inside the PiP box.
 * - **Stage 2:** Launch [PipEvictionActivity], which enters `WINDOWING_MODE_PINNED` for ~160 ms
 *   and calls `finishAndRemoveTask()`. Android allows only ONE pinned PiP window system-wide,
 *   so this forcibly evicts any third-party PiP window out of pinned mode.
 * - **Stage 3:** If an OEM freeform floating window still remains and its package is known,
 *   bring it to fullscreen, send `BACK` x2 + `HOME`, and kill its background process.
 */
object PipDismissController {

    private const val TAG = "SG_PIP_DISMISS"
    private const val SELF_PACKAGE = "com.paulfruitful.screenguard"

    private val dismissScope = CoroutineScope(Dispatchers.Default + SupervisorJob())
    private val mainHandler = Handler(Looper.getMainLooper())
    private val dismissing = AtomicBoolean(false)

    fun isDismissing(): Boolean = dismissing.get()

    /**
     * Pure JVM-testable matcher for Android SystemUI / OEM PiP close & dismiss controls.
     * Strictly rejects expand, fullscreen, settings, play/pause, mute, and navigation buttons.
     */
    fun isPipCloseNode(
        contentDescription: String?,
        text: String?,
        viewIdResourceName: String?
    ): Boolean {
        val desc = contentDescription?.trim()?.lowercase().orEmpty()
        val label = text?.trim()?.lowercase().orEmpty()
        val resId = viewIdResourceName?.trim()?.lowercase().orEmpty()
        val combined = "$desc $label $resId".trim()
        if (combined.isBlank()) return false

        val forbidden = listOf(
            "expand", "fullscreen", "full screen", "settings", "setting",
            "play", "pause", "next", "previous", "rewind", "forward",
            "mute", "volume", "resize", "move", "drag", "caption", "subtitle"
        )
        if (forbidden.any { combined.contains(it) }) return false

        val closeResourceIds = listOf(
            "dismiss", "pip_dismiss", "close_button", "btn_close", "pip_close",
            "action_close", "close_pip", "exit_pip"
        )
        if (closeResourceIds.any { resId.contains(it) }) return true

        val closeLabels = listOf(
            "close", "dismiss", "exit picture-in-picture", "close picture-in-picture",
            "exit pip", "close pip", "close video", "close floating"
        )
        return closeLabels.any { desc == it || label == it || desc.contains(it) || label.contains(it) }
    }

    /**
     * Computes drag-to-dismiss endpoints from the center of a PiP window to Android's universal
     * bottom-center SystemUI dismiss circle (`50% W, 89% H`).
     */
    fun computeDragToDismissEndpoints(
        pipLeft: Int,
        pipTop: Int,
        pipRight: Int,
        pipBottom: Int,
        screenWidth: Int,
        screenHeight: Int
    ): PipDragEndpoints {
        val safeW = screenWidth.coerceAtLeast(100)
        val safeH = screenHeight.coerceAtLeast(100)
        val startX = ((pipLeft + pipRight) / 2f).coerceIn(8f, safeW - 8f)
        val startY = ((pipTop + pipBottom) / 2f).coerceIn(8f, safeH - 8f)
        val endX = (safeW * 0.50f).coerceIn(16f, safeW - 16f)
        val endY = (safeH * 0.89f).coerceIn(16f, safeH - 16f)
        return PipDragEndpoints(startX = startX, startY = startY, endX = endX, endY = endY)
    }

    /**
     * Computes the approximate tap point for the top-right `X` close icon inside a PiP box
     * after tapping once to reveal the PiP overlay controls.
     */
    fun computeTopRightCloseTapPoint(
        pipLeft: Int,
        pipTop: Int,
        pipRight: Int,
        pipBottom: Int,
        density: Float
    ): PipTapPoint {
        val insetPx = (24f * density.coerceIn(1f, 4f)).coerceAtMost(
            minOf((pipRight - pipLeft) * 0.28f, (pipBottom - pipTop) * 0.28f).coerceAtLeast(8f)
        )
        val x = (pipRight - insetPx).coerceIn(pipLeft + 4f, pipRight - 4f)
        val y = (pipTop + insetPx).coerceIn(pipTop + 4f, pipBottom - 4f)
        return PipTapPoint(x = x, y = y)
    }

    /**
     * Asynchronously terminates all active PiP / floating video windows behind the opaque overlay
     * and invokes [onComplete] on the Main thread with `true` if no PiP window remains.
     */
    fun dismissActivePipWindows(
        context: Context,
        service: AccessibilityService?,
        overlayController: OverlayController?,
        extraTargetPackages: Collection<String> = emptyList(),
        onComplete: (dismissed: Boolean) -> Unit
    ) {
        val appCtx = context.applicationContext
        if (!dismissing.compareAndSet(false, true)) {
            mainHandler.post { onComplete(false) }
            return
        }

        dismissScope.launch {
            var dismissed = false
            val knownPipPackages = LinkedHashSet<String>()
            extraTargetPackages.forEach { pkg ->
                if (pkg.isNotBlank() && pkg != "None" && pkg != SELF_PACKAGE && pkg != "pip_overlay") {
                    knownPipPackages.add(pkg)
                }
            }

            try {
                PipAndMediaBlocker.pauseActiveMediaAndPip(appCtx)

                if (service == null) {
                    // Fallback without AccessibilityService: try PipEvictionActivity + kill
                    PipEvictionActivity.launch(appCtx)
                    delay(420L)
                    killAllTargetPackages(appCtx, knownPipPackages)
                    dismissed = true
                    return@launch
                }

                knownPipPackages.addAll(ActiveWindowResolver.getPictureInPicturePackageNames(service))
                val initialBounds = ActiveWindowResolver.getPictureInPictureWindowBounds(service)
                if (initialBounds.isEmpty()) {
                    dismissed = true
                    return@launch
                }

                val dm = service.resources?.displayMetrics
                val screenW = dm?.widthPixels ?: 1080
                val screenH = dm?.heightPixels ?: 2400
                val density = dm?.density ?: 2.75f

                // STAGE 1: Gesture & Accessibility-node dismissal BEHIND our 100% opaque overlay
                try {
                    overlayController?.setTouchPassthroughForSystemDismiss(true)
                    delay(50L)

                    // Stage 1A: Click existing close node OR tap PiP center to reveal SystemUI close button
                    var currentBounds = ActiveWindowResolver.getPictureInPictureWindowBounds(service)
                    if (currentBounds.isNotEmpty()) {
                        if (!tryClickPipCloseNode(service, currentBounds)) {
                            val box = currentBounds.first()
                            dispatchTap(service, box.exactCenterX(), box.exactCenterY())
                            delay(200L)
                            tryClickPipCloseNode(service, currentBounds)
                        }
                        delay(240L)
                    }

                    dismissed = !ActiveWindowResolver.hasPictureInPictureWindow(service)
                    if (dismissed) {
                        Log.i(TAG, "PiP dismissed via Stage 1A (SystemUI close node)")
                    }

                    // Stage 1B: Universal drag-to-dismiss to bottom-center SystemUI X target
                    if (!dismissed) {
                        currentBounds = ActiveWindowResolver.getPictureInPictureWindowBounds(service)
                        if (currentBounds.isNotEmpty()) {
                            val box = currentBounds.first()
                            val drag = computeDragToDismissEndpoints(
                                pipLeft = box.left,
                                pipTop = box.top,
                                pipRight = box.right,
                                pipBottom = box.bottom,
                                screenWidth = screenW,
                                screenHeight = screenH
                            )
                            dispatchDragToDismiss(service, drag)
                            delay(280L)
                            dismissed = !ActiveWindowResolver.hasPictureInPictureWindow(service)
                            if (dismissed) {
                                Log.i(TAG, "PiP dismissed via Stage 1B (drag-to-dismiss)")
                            }
                        } else {
                            dismissed = true
                        }
                    }

                    // Stage 1C: Tap center to wake controls + tap top-right X inside PiP box
                    if (!dismissed) {
                        currentBounds = ActiveWindowResolver.getPictureInPictureWindowBounds(service)
                        if (currentBounds.isNotEmpty()) {
                            val box = currentBounds.first()
                            dispatchTap(service, box.exactCenterX(), box.exactCenterY())
                            delay(190L)
                            val closeTap = computeTopRightCloseTapPoint(
                                pipLeft = box.left,
                                pipTop = box.top,
                                pipRight = box.right,
                                pipBottom = box.bottom,
                                density = density
                            )
                            dispatchTap(service, closeTap.x, closeTap.y)
                            delay(250L)
                            dismissed = !ActiveWindowResolver.hasPictureInPictureWindow(service)
                            if (dismissed) {
                                Log.i(TAG, "PiP dismissed via Stage 1C (top-right X tap)")
                            }
                        } else {
                            dismissed = true
                        }
                    }
                } finally {
                    overlayController?.setTouchPassthroughForSystemDismiss(false)
                }

                // STAGE 2: Android single-pinned-task PiP eviction (works even if gestures are blocked!)
                if (!dismissed) {
                    Log.i(TAG, "Stage 1 did not dismiss PiP; invoking Stage 2 PipEvictionActivity")
                    PipEvictionActivity.launch(service)
                    delay(480L)
                    dismissed = !ActiveWindowResolver.hasPictureInPictureWindow(service)
                    if (dismissed) {
                        Log.i(TAG, "PiP dismissed via Stage 2 (PipEvictionActivity single-slot eviction)")
                    }
                }

                // STAGE 3: Fullscreen-expand + BACK x2 + HOME fallback for stubborn OEM freeform windows
                if (!dismissed && knownPipPackages.isNotEmpty()) {
                    val primaryPipPkg = knownPipPackages.first()
                    Log.i(TAG, "Stage 2 did not dismiss PiP; invoking Stage 3 expand-and-close for $primaryPipPkg")
                    try {
                        val launchIntent = appCtx.packageManager.getLaunchIntentForPackage(primaryPipPkg)?.apply {
                            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_REORDER_TO_FRONT)
                        }
                        if (launchIntent != null) {
                            service.startActivity(launchIntent)
                            delay(240L)
                        }
                        service.performGlobalAction(AccessibilityService.GLOBAL_ACTION_BACK)
                        delay(120L)
                        service.performGlobalAction(AccessibilityService.GLOBAL_ACTION_BACK)
                        delay(120L)
                        service.performGlobalAction(AccessibilityService.GLOBAL_ACTION_HOME)
                        delay(220L)
                    } catch (_: Exception) {
                    }
                    dismissed = !ActiveWindowResolver.hasPictureInPictureWindow(service)
                }

                // Final cleanup: pause media & kill background processes now that PiP is no longer visible
                PipAndMediaBlocker.pauseActiveMediaAndPip(appCtx)
                killAllTargetPackages(appCtx, knownPipPackages)
            } catch (e: Exception) {
                Log.w(TAG, "PiP dismissal error: ${e.message}")
            } finally {
                overlayController?.setTouchPassthroughForSystemDismiss(false)
                dismissing.set(false)
                mainHandler.post { onComplete(dismissed) }
            }
        }
    }

    private fun killAllTargetPackages(context: Context, targetPackages: Set<String>) {
        try {
            val am = context.getSystemService(Context.ACTIVITY_SERVICE) as? ActivityManager
            for (pkg in targetPackages) {
                if (pkg.isBlank() || pkg == SELF_PACKAGE || ActiveWindowResolver.isLauncherPackage(pkg)) continue
                try {
                    am?.killBackgroundProcesses(pkg)
                } catch (_: Exception) {
                }
            }
            PipAndMediaBlocker.killCandidatePipPackages(context)
        } catch (_: Exception) {
        }
    }

    private suspend fun tryClickPipCloseNode(
        service: AccessibilityService,
        pipBoundsList: List<Rect>
    ): Boolean {
        val windows = try {
            service.windows
        } catch (_: Exception) {
            null
        } ?: return false

        for (win in windows) {
            val winRect = Rect()
            win.getBoundsInScreen(winRect)
            val isPipWin = Build.VERSION.SDK_INT >= Build.VERSION_CODES.O && win.isInPictureInPictureMode
            val isSystemUiOverlay = win.type == AccessibilityWindowInfo.TYPE_SYSTEM ||
                win.type == AccessibilityWindowInfo.TYPE_ACCESSIBILITY_OVERLAY ||
                win.type == AccessibilityWindowInfo.TYPE_APPLICATION
            if (!isPipWin && !isSystemUiOverlay) continue

            val overlapsPip = pipBoundsList.any { pip -> Rect.intersects(pip, winRect) }
            if (!isPipWin && !overlapsPip) continue

            val root = try {
                win.root
            } catch (_: Exception) {
                null
            } ?: continue

            val pkg = root.packageName?.toString().orEmpty()
            if (pkg == SELF_PACKAGE) {
                safeRecycle(root)
                continue
            }

            val hitBounds = findAndClickCloseNode(root)
            safeRecycle(root)
            if (hitBounds != null) {
                if (hitBounds.width() > 0 && hitBounds.height() > 0) {
                    // Also dispatch a physical tap on the close button center in case ACTION_CLICK is ignored
                    dispatchTap(service, hitBounds.exactCenterX(), hitBounds.exactCenterY())
                }
                return true
            }
        }
        return false
    }

    private fun findAndClickCloseNode(root: AccessibilityNodeInfo): Rect? {
        val queue = ArrayDeque<AccessibilityNodeInfo>()
        queue.add(root)
        var visited = 0
        try {
            while (queue.isNotEmpty() && visited < 80) {
                val node = queue.removeFirst()
                visited++
                try {
                    val matched = isPipCloseNode(
                        contentDescription = node.contentDescription?.toString(),
                        text = node.text?.toString(),
                        viewIdResourceName = node.viewIdResourceName
                    )
                    if (matched && node.isVisibleToUser) {
                        val clicked = try {
                            node.performAction(AccessibilityNodeInfo.ACTION_CLICK)
                        } catch (_: Exception) {
                            false
                        }
                        val rect = Rect()
                        node.getBoundsInScreen(rect)
                        return if (clicked) Rect(0, 0, 0, 0) else rect
                    }
                    val count = node.childCount.coerceAtMost(16)
                    for (i in 0 until count) {
                        if (visited + queue.size >= 80) break
                        node.getChild(i)?.let { queue.addLast(it) }
                    }
                } finally {
                    if (node !== root) {
                        safeRecycle(node)
                    }
                }
            }
        } finally {
            while (queue.isNotEmpty()) {
                val leftover = queue.removeFirst()
                if (leftover !== root) safeRecycle(leftover)
            }
        }
        return null
    }

    private suspend fun dispatchTap(
        service: AccessibilityService,
        x: Float,
        y: Float
    ): Boolean {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.N) return false
        val path = Path().apply { moveTo(x, y) }
        val stroke = GestureDescription.StrokeDescription(path, 0L, 45L)
        val gesture = GestureDescription.Builder().addStroke(stroke).build()
        return dispatchGestureAwait(service, gesture, 350L)
    }

    private suspend fun dispatchDragToDismiss(
        service: AccessibilityService,
        endpoints: PipDragEndpoints
    ): Boolean {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.N) return false
        val path = Path().apply {
            moveTo(endpoints.startX, endpoints.startY)
            // Drag smoothly to bottom-center dismiss circle, then nudge 2px to dwell on target
            lineTo(endpoints.endX, endpoints.endY)
            lineTo(endpoints.endX, (endpoints.endY + 2f).coerceAtLeast(endpoints.endY))
        }
        val stroke = GestureDescription.StrokeDescription(path, 0L, 420L)
        val gesture = GestureDescription.Builder().addStroke(stroke).build()
        return dispatchGestureAwait(service, gesture, 750L)
    }

    private suspend fun dispatchGestureAwait(
        service: AccessibilityService,
        gesture: GestureDescription,
        timeoutMs: Long
    ): Boolean {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.N) return false
        return withTimeoutOrNull(timeoutMs) {
            suspendCancellableCoroutine { cont ->
                try {
                    val dispatched = service.dispatchGesture(
                        gesture,
                        object : AccessibilityService.GestureResultCallback() {
                            override fun onCompleted(gestureDescription: GestureDescription?) {
                                if (cont.isActive) cont.resume(true)
                            }

                            override fun onCancelled(gestureDescription: GestureDescription?) {
                                if (cont.isActive) cont.resume(false)
                            }
                        },
                        null
                    )
                    if (!dispatched && cont.isActive) {
                        cont.resume(false)
                    }
                } catch (_: Exception) {
                    if (cont.isActive) cont.resume(false)
                }
            }
        } ?: false
    }

    private fun safeRecycle(node: AccessibilityNodeInfo) {
        try {
            @Suppress("DEPRECATION")
            node.recycle()
        } catch (_: Exception) {
        }
    }
}
