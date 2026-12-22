package com.paulfruitful.screenguard.protection

import android.accessibilityservice.AccessibilityService
import android.app.ActivityManager
import android.content.Context
import android.content.Intent
import android.content.res.Configuration
import android.net.Uri
import android.os.Handler
import android.os.Looper
import android.provider.Browser
import com.paulfruitful.screenguard.MainActivity
import com.paulfruitful.screenguard.accessibility.ActiveWindowResolver
import com.paulfruitful.screenguard.accessibility.PipAndMediaBlocker
import com.paulfruitful.screenguard.accessibility.PipDismissController
import com.paulfruitful.screenguard.accessibility.ScreenGuardAccessibilityService
import com.paulfruitful.screenguard.accountability.AccountabilityManager
import com.paulfruitful.screenguard.bridge.EventBridge
import com.paulfruitful.screenguard.classifier.ClassificationResult
import com.paulfruitful.screenguard.cooloff.CoolOffActivity
import com.paulfruitful.screenguard.cooloff.CoolOffConfigStore
import com.paulfruitful.screenguard.cooloff.CoolOffGateManager
import com.paulfruitful.screenguard.cooloff.TriggerFrequencyTracker
import com.paulfruitful.screenguard.doomscroll.BehaviouralProtectionCoordinator
import com.paulfruitful.screenguard.doomscroll.DoomscrollInterventionLevel
import com.paulfruitful.screenguard.storage.ActivityLogRecord
import com.paulfruitful.screenguard.storage.LocalStorage
import com.paulfruitful.screenguard.storage.UserPreferencesData

/**
 * Central coordinator that connects:
 * - [ScreenGuardAccessibilityService] foreground app/window & screen-off lifecycle events
 * - [DetectionEngine] classification results
 * - [ProtectionDecisionEngine] category-specific policy & temporal state machine
 * - [ScreenGuardOverlayController] native WindowManager protective overlay
 * - [LocalStorage] & [EventBridge] persistence and React Native telemetry
 */
object ProtectionCoordinator {

    private const val SELF_PACKAGE = "com.paulfruitful.screenguard"

    private val lock = Any()
    private val mainHandler = Handler(Looper.getMainLooper())
    private val decisionEngine = ProtectionDecisionEngine()

    @Volatile
    private var appContext: Context? = null

    @Volatile
    private var overlayController: ScreenGuardOverlayController? = null

    @Volatile
    private var activeProtectedPackage: String = "None"

    @Volatile
    private var activeProtectedWindowId: Int = -1

    @Volatile
    private var activeTriggerModelVersion: String = ""

    @Volatile
    private var activeProtectedAppLabel: String = "None"

    @Volatile
    private var activeTriggerCategory: String = "NONE"

    @Volatile
    private var activeConfidence: Float = 0f

    @Volatile
    private var activeInterventionSource: InterventionSource = InterventionSource.VISUAL_CONTENT

    @Volatile
    private var suppressHideOnAppSwitchUntilMs: Long = 0L

    fun isOverlayVisible(): Boolean = overlayController?.isVisible() == true

    fun isInInteractiveBreakOrCoolOff(): Boolean = overlayController?.isInInteractiveBreakOrCoolOff() == true

    fun getActiveProtectedPackage(): String = activeProtectedPackage

    fun getActiveProtectedWindowId(): Int = activeProtectedWindowId

    fun getActiveInterventionSource(): InterventionSource = activeInterventionSource

    fun isDeterministicUrlTrigger(): Boolean =
        activeTriggerModelVersion == ProtectionDecisionEngine.DETERMINISTIC_URL_MODEL_VERSION

    fun setOverlayTransparentForProbe(transparent: Boolean) {
        // Security hardening: never flash an active Protective Shield or Cool-Off overlay
        // transparent (alpha = 0f), preventing screenshot timing bypasses.
        if (!transparent) {
            overlayController?.setTemporarilyTransparentForProbe(false)
        }
    }

    fun init(context: Context) {
        if (overlayController != null && appContext != null) return
        synchronized(lock) {
            val ctx = context.applicationContext
            appContext = ctx
            LocalStorage.init(ctx)
            if (overlayController == null) {
                overlayController = ScreenGuardOverlayController(
                    appContext = ctx,
                    onReturnToSafetyClicked = { reason -> handleReturnToSafety(reason) },
                    onCoolOffClicked = { reason -> handleOpenCoolOff(reason) },
                    onCheckScreenSafetyClicked = { reason -> handleCheckScreenSafety(reason) },
                    onOpenScriptureClicked = { reason, verse -> handleOpenScripture(reason, verse) },
                    onDismissClicked = { reason -> handleManualDismiss(reason) }
                )
            }
        }
    }

    fun buildPolicyConfig(prefs: UserPreferencesData): ProtectionPolicyConfig {
        val baseConfig = ProtectionPolicyConfig.forMode(
            mode = ProtectionSensitivityMode.STRICT,
            baseConfidenceThreshold = prefs.confidenceThreshold,
            confirmationFrames = 2,
            allowDismiss = false
        )
        return baseConfig.copy(
            sensitivityMode = ProtectionSensitivityMode.STRICT,
            interveneOnSuggestiveInStrict = true,
            allowManualDismiss = false,
            dismissCooldownMs = 0L
        )
    }

    fun onClassificationResult(
        context: Context,
        result: ClassificationResult,
        appLabel: String
    ): ProtectionDecision {
        init(context)
        val prefs = LocalStorage.getPreferences(context)
        val policy = buildPolicyConfig(prefs)
        val pkg = result.packageName.ifBlank {
            ScreenGuardAccessibilityService.currentForegroundPackage
        }
        val isExcluded = !ProtectedAppPolicy.isNonExcludable(context, pkg) &&
            (prefs.excludedPackages.contains(pkg) || pkg == SELF_PACKAGE)

        val decision = decisionEngine.evaluate(
            result = result,
            packageName = pkg,
            protectionEnabled = prefs.protectionEnabled,
            isExcludedPackage = isExcluded,
            policy = policy
        )

        val overlayEnabledByBehavior = prefs.interventionBehavior != "LOG_ONLY"

        if (decision.shouldShowOverlay && overlayEnabledByBehavior) {
            activeProtectedPackage = pkg
            if (result.windowId >= 0) {
                activeProtectedWindowId = result.windowId
            }
            if (decision.directive == DecisionDirective.TRIGGER_PROTECTION) {
                activeTriggerModelVersion = result.modelVersion
            }
            activeProtectedAppLabel = appLabel.ifBlank { pkg }
            activeTriggerCategory = decision.triggerCategory
            activeConfidence = decision.rawConfidence
            activeInterventionSource = InterventionSource.VISUAL_CONTENT

            val frequencyState = if (decision.directive == DecisionDirective.TRIGGER_PROTECTION) {
                TriggerFrequencyTracker.recordShieldActivation(context)
            } else {
                TriggerFrequencyTracker.getState(context)
            }

            val blockReasonLabel = formatVisualBlockReason(result, decision)
            val reason = ProtectionReason(
                packageName = pkg,
                appLabel = activeProtectedAppLabel,
                windowId = result.windowId,
                triggerCategory = decision.triggerCategory,
                confidence = decision.rawConfidence,
                smoothedConfidence = decision.smoothedConfidence,
                consecutiveConfirmations = decision.consecutivePositiveCount,
                requiredConfirmations = policy.confirmationFramesRequired,
                sensitivityMode = policy.sensitivityMode,
                allowManualDismiss = policy.allowManualDismiss,
                overlayState = decision.targetOverlayState,
                isCoolOffEscalated = frequencyState.isEscalated,
                recentTriggerCount = frequencyState.recentActivationCount,
                customContextMeta = blockReasonLabel
            )

            if (decision.directive == DecisionDirective.TRIGGER_PROTECTION) {
                overlayController?.showProtection(reason)
                LocalStorage.recordProtectionTriggered(context, pkg)
                LocalStorage.appendActivityLog(
                    context,
                    ActivityLogRecord(
                        type = "SUSPICIOUS_DETECTED",
                        title = "Protective Overlay Displayed (${decision.triggerCategory})",
                        detail = "${decision.reasonSummary} in $activeProtectedAppLabel ($pkg) · Mode: ${policy.sensitivityMode.name}",
                        packageName = pkg,
                        category = decision.triggerCategory,
                        nudityScore = result.nudityScore,
                        explicitScore = result.explicitScore,
                        suggestiveScore = result.suggestiveScore,
                        safeScore = result.safeScore,
                        confirmedIntervention = true
                    )
                )
            } else {
                overlayController?.updateProtection(reason)
            }
        } else if (decision.shouldHideOverlay &&
            activeInterventionSource == InterventionSource.VISUAL_CONTENT &&
            overlayController?.isVisible() == true
        ) {
            if (decision.directive == DecisionDirective.CLEAR_PROTECTION) {
                if (result.frameHash.isNotBlank()) {
                    ProactiveShieldGate.recordClearedSafeFrame(pkg, result.frameHash)
                }
                overlayController?.fadeOutProtection()
                LocalStorage.recordAutoRecovery(context)
                LocalStorage.appendActivityLog(
                    context,
                    ActivityLogRecord(
                        type = "SERVICE_STATE",
                        title = "Protective Overlay Faded Away (Safe Content Confirmed)",
                        detail = "${decision.reasonSummary} in $pkg.",
                        packageName = pkg
                    )
                )
            } else {
                overlayController?.hideProtection()
            }
            clearActiveMetadata()
        }

        val summary = getActivitySummary(context)
        EventBridge.emitProtectionStateChanged(summary, decision)
        return decision
    }

    fun onForegroundAppChanged(
        context: Context,
        newPackageName: String,
        newAppLabel: String,
        windowId: Int
    ) {
        init(context)
        val nowMs = System.currentTimeMillis()
        // Never dismiss our Protective Shield or Cool-Off overlay for transient system utilities
        // (OEM screenshot capture tools like com.miui.screenshot / smartcapture, SystemUI, toasts,
        // volume panels, IMEs) or while our own shutdown/Cool-Off flow is active.
        if (ActiveWindowResolver.isTransientSystemOverlay(newPackageName) ||
            PipDismissController.isDismissing() ||
            overlayController?.isInInteractiveBreakOrCoolOff() == true ||
            nowMs < suppressHideOnAppSwitchUntilMs
        ) {
            return
        }
        if (overlayController?.isVisible() == true &&
            activeProtectedPackage.isNotBlank() &&
            newPackageName == activeProtectedPackage
        ) {
            return
        }
        val wasVisible = decisionEngine.onForegroundAppChanged(newPackageName)
        if (wasVisible || overlayController?.isVisible() == true) {
            overlayController?.hideProtection()
            clearActiveMetadata()
            LocalStorage.appendActivityLog(
                context,
                ActivityLogRecord(
                    type = "SERVICE_STATE",
                    title = "Protective Overlay Cleared on App Switch",
                    detail = "User switched foreground application to $newAppLabel ($newPackageName, window $windowId).",
                    packageName = newPackageName
                )
            )
        }
        EventBridge.emitProtectionStateChanged(getActivitySummary(context))
    }

    fun onScreenTurnedOff(context: Context) {
        init(context)
        // Keep BOTH an active Cool-Off session AND an active Protective Shield locked across
        // device sleep/lock/unlock so sleeping the phone never dismisses protection.
        if (overlayController?.isVisible() == true ||
            overlayController?.isInInteractiveBreakOrCoolOff() == true
        ) {
            return
        }
        decisionEngine.resetAll()
        clearActiveMetadata()
        EventBridge.emitProtectionStateChanged(getActivitySummary(context))
    }

    fun onUserUnlocked(context: Context) {
        init(context)
        if (overlayController?.isVisible() == true) {
            overlayController?.ensureVisibleOnUnlock()
            EventBridge.emitProtectionStateChanged(getActivitySummary(context))
        }
    }

    fun onProtectionPaused(context: Context) {
        init(context)
        overlayController?.hideProtection()
        decisionEngine.resetAll()
        clearActiveMetadata()
        EventBridge.emitProtectionStateChanged(getActivitySummary(context))
    }

    fun onServiceDisconnected(context: Context) {
        init(context)
        overlayController?.hideProtection()
        decisionEngine.resetAll()
        clearActiveMetadata()
        EventBridge.emitProtectionStateChanged(getActivitySummary(context))
    }

    fun onConfigurationChanged(newConfig: Configuration?) {
        overlayController?.onConfigurationChanged(newConfig)
    }

    fun dismissActiveOverlayFromUi(context: Context): ProtectionActivitySummary {
        init(context)
        val pkg = activeProtectedPackage.ifBlank {
            ScreenGuardAccessibilityService.currentForegroundPackage
        }
        overlayController?.hideProtection()
        decisionEngine.onUserDismissedOverlay(pkg)
        LocalStorage.recordProtectionDismissed(context)
        clearActiveMetadata()
        val summary = getActivitySummary(context)
        EventBridge.emitProtectionStateChanged(summary)
        return summary
    }

    /**
     * Triggers a live protective overlay for diagnostic verification (e.g., testing full-screen
     * coverage, orientation changes, touch interception, and action buttons over Screen Guard
     * or over a third-party application after a delay).
     */
    fun triggerDiagnosticOverlayTest(
        context: Context,
        testCategory: String = "EXPLICIT",
        autoHideDurationMs: Long = 0L
    ): ProtectionActivitySummary {
        init(context)
        val prefs = LocalStorage.getPreferences(context)
        val policy = buildPolicyConfig(prefs)
        val fgPkg = ScreenGuardAccessibilityService.currentForegroundPackage.ifBlank { SELF_PACKAGE }
        val fgLabel = ScreenGuardAccessibilityService.currentForegroundAppLabel.ifBlank { "Active Window" }
        val fgWinId = ScreenGuardAccessibilityService.currentWindowId

        activeProtectedPackage = fgPkg
        activeProtectedAppLabel = fgLabel
        activeTriggerCategory = testCategory
        activeConfidence = 0.96f

        val freqState = TriggerFrequencyTracker.getState(context)
        val reason = ProtectionReason(
            packageName = fgPkg,
            appLabel = fgLabel,
            windowId = fgWinId,
            triggerCategory = testCategory,
            confidence = 0.96f,
            smoothedConfidence = 0.94f,
            consecutiveConfirmations = policy.confirmationFramesRequired,
            requiredConfirmations = policy.confirmationFramesRequired,
            sensitivityMode = policy.sensitivityMode,
            allowManualDismiss = policy.allowManualDismiss,
            overlayState = OverlayState.PROTECTED,
            isCoolOffEscalated = freqState.isEscalated,
            recentTriggerCount = freqState.recentActivationCount
        )

        overlayController?.showProtection(reason)
        LocalStorage.recordProtectionTriggered(context, fgPkg)
        LocalStorage.appendActivityLog(
            context,
            ActivityLogRecord(
                type = "SUSPICIOUS_DETECTED",
                title = "Diagnostic Protective Overlay Triggered ($testCategory)",
                detail = "Overlay attached over $fgLabel ($fgPkg) · Mode: ${policy.sensitivityMode.name}",
                packageName = fgPkg,
                category = testCategory,
                explicitScore = 0.96f,
                confirmedIntervention = true
            )
        )

        if (autoHideDurationMs in 1000L..30_000L) {
            mainHandler.postDelayed({
                if (overlayController?.isVisible() == true) {
                    overlayController?.hideProtection()
                    clearActiveMetadata()
                    appContext?.let { ctx ->
                        EventBridge.emitProtectionStateChanged(getActivitySummary(ctx))
                    }
                }
            }, autoHideDurationMs)
        }

        val summary = getActivitySummary(context)
        EventBridge.emitProtectionStateChanged(summary)
        return summary
    }

    fun getActivitySummary(context: Context): ProtectionActivitySummary {
        init(context)
        val prefs = LocalStorage.getPreferences(context)
        val policy = buildPolicyConfig(prefs)
        val stats = LocalStorage.getProtectionStats(context)
        val visible = overlayController?.isVisible() == true
        val engineState = decisionEngine.getCurrentState()
        val effectiveState = if (visible && engineState == OverlayState.HIDDEN) {
            OverlayState.PROTECTED
        } else {
            engineState
        }
        val fgPkg = ScreenGuardAccessibilityService.currentForegroundPackage
        val cooldownMs = decisionEngine.getDismissCooldownRemainingMs(fgPkg, policy)

        return ProtectionActivitySummary(
            overlayState = effectiveState.name,
            overlayVisible = visible,
            activeProtectedPackage = if (visible) activeProtectedPackage else "None",
            activeProtectedAppLabel = if (visible) activeProtectedAppLabel else "None",
            activeTriggerCategory = if (visible) activeTriggerCategory else decisionEngine.getActiveTriggerCategory(),
            activeConfidence = if (visible) activeConfidence else decisionEngine.getSmoothedConfidence(),
            sensitivityMode = policy.sensitivityMode.name,
            totalProtectionEvents = stats.totalProtectionEvents,
            protectedAppsCount = stats.protectedPackages.size,
            protectedPackageNames = stats.protectedPackages.toList(),
            totalDismissals = stats.totalDismissals,
            totalReturnToSafetyClicks = stats.totalReturnToSafetyClicks,
            totalAutoRecoveries = stats.totalAutoRecoveries,
            cooldownRemainingMs = cooldownMs,
            lastOverlayError = overlayController?.getLastError() ?: "NONE"
        )
    }

    private fun handleReturnToSafety(reason: ProtectionReason) {
        val ctx = appContext ?: return
        decisionEngine.resetAll()
        LocalStorage.recordReturnToSafetyClicked(ctx)

        val targetPkg = reason.packageName.ifBlank {
            ScreenGuardAccessibilityService.currentForegroundPackage
        }

        // Doomscroll "Take a Break": exit video/PiP + close & shut down app cleanly, then suggest
        // cooling off for ANY time interval of the user's choosing.
        if (reason.interventionSource == InterventionSource.DOOMSCROLL_GENTLE) {
            suppressHideOnAppSwitchUntilMs = System.currentTimeMillis() + 3000L
            closeAndShutdownUnderlyingApp(ctx, targetPkg)
            val defaultMin = CoolOffConfigStore.load(ctx).safeDurationMinutes
            overlayController?.showTakeABreakChooser(
                closedAppName = reason.appLabel.ifBlank { targetPkg },
                defaultMinutes = defaultMin,
                onStartCoolOff = { chosenMinutes ->
                    launchCoolOffFlow(
                        ctx = ctx,
                        targetPkg = targetPkg,
                        appLabel = reason.appLabel,
                        isEscalated = false,
                        requestedDurationMinutes = chosenMinutes,
                        forceNewSession = true,
                        appAlreadyClosed = true
                    )
                },
                onSkipBreak = {
                    overlayController?.hideProtection()
                    clearActiveMetadata()
                    EventBridge.emitProtectionStateChanged(getActivitySummary(ctx))
                }
            )
            LocalStorage.appendActivityLog(
                ctx,
                ActivityLogRecord(
                    type = "SERVICE_STATE",
                    title = "User Clicked 'Take a Break'",
                    detail = "Closed and shut down ${reason.appLabel} ($targetPkg) and opened custom Cool-Off duration chooser.",
                    packageName = targetPkg
                )
            )
            EventBridge.emitProtectionStateChanged(getActivitySummary(ctx))
            return
        }

        // Porn Shield "Return to Safe Browsing" / Doomscroll Strong "Return to Safe Home":
        // If a Picture-in-Picture (PiP) video is active, terminate the PiP window behind our
        // 100% opaque shield first (gesture close -> drag-to-dismiss -> single-slot PiP eviction)
        // before returning to Screen Guard Home, so the PiP never lingers and re-triggers a loop!
        val service = ScreenGuardAccessibilityService.getActiveInstance()
        val hasPipActive = targetPkg == "pip_overlay" ||
            (service != null && ActiveWindowResolver.hasPictureInPictureWindow(service))

        if (hasPipActive) {
            suppressHideOnAppSwitchUntilMs = System.currentTimeMillis() + 5_000L
            overlayController?.setCheckSafetyFeedback(
                checking = true,
                statusText = "Closing floating video…"
            )
            PipDismissController.dismissActivePipWindows(
                context = ctx,
                service = service,
                overlayController = overlayController,
                extraTargetPackages = listOf(targetPkg)
            ) { dismissed ->
                decisionEngine.resetAll()
                clearActiveMetadata()
                suppressHideOnAppSwitchUntilMs = System.currentTimeMillis() + 1_800L
                navigateToApplicationHomePage(ctx, targetPkg)
                mainHandler.postDelayed({
                    overlayController?.setCheckSafetyFeedback(checking = false, statusText = null)
                    overlayController?.hideProtection()
                    EventBridge.emitProtectionStateChanged(getActivitySummary(ctx))
                }, 360L)
                LocalStorage.appendActivityLog(
                    ctx,
                    ActivityLogRecord(
                        type = "SERVICE_STATE",
                        title = "User Clicked 'Return to Safe Browsing' (PiP Closed)",
                        detail = "Dismissed floating PiP video (dismissed=$dismissed) for ${reason.appLabel} ($targetPkg) and returned to safe Home.",
                        packageName = targetPkg
                    )
                )
            }
            return
        }

        // Standard (non-PiP) app shutdown: close video, exit offending page, go Home, kill background process
        suppressHideOnAppSwitchUntilMs = System.currentTimeMillis() + 2000L
        closeAndShutdownUnderlyingApp(ctx, targetPkg)
        clearActiveMetadata()
        mainHandler.postDelayed({
            navigateToApplicationHomePage(ctx, targetPkg)
        }, 340L)
        mainHandler.postDelayed({
            overlayController?.hideProtection()
            EventBridge.emitProtectionStateChanged(getActivitySummary(ctx))
        }, 620L)

        LocalStorage.appendActivityLog(
            ctx,
            ActivityLogRecord(
                type = "SERVICE_STATE",
                title = "User Clicked 'Return to Safe Browsing'",
                detail = "Closed and shut down ${reason.appLabel} ($targetPkg) and returned to safe Home.",
                packageName = targetPkg
            )
        )
    }

    private fun handleCheckScreenSafety(reason: ProtectionReason) {
        val ctx = appContext ?: return
        val targetPkg = reason.packageName.ifBlank { activeProtectedPackage }
        val targetWinId = if (reason.windowId >= 0) reason.windowId else activeProtectedWindowId
        val service = ScreenGuardAccessibilityService.getActiveInstance()
        if (service == null) {
            overlayController?.setCheckSafetyFeedback(
                checking = false,
                statusText = "Accessibility service unavailable"
            )
            return
        }
        overlayController?.setCheckSafetyFeedback(checking = true)
        service.triggerManualScreenSafetyRecheck(
            targetPkg = targetPkg,
            targetWinId = targetWinId
        )
    }

    fun onManualSafetyRecheckCleared(
        context: Context,
        packageName: String,
        frameHash: String,
        reasonDetail: String
    ) {
        init(context)
        if (frameHash.isNotBlank()) {
            ProactiveShieldGate.recordClearedSafeFrame(packageName, frameHash)
        }
        decisionEngine.resetAll()
        overlayController?.setCheckSafetyFeedback(checking = false, statusText = null)
        overlayController?.fadeOutProtection()
        LocalStorage.recordAutoRecovery(context)
        LocalStorage.appendActivityLog(
            context,
            ActivityLogRecord(
                type = "SERVICE_STATE",
                title = "Protective Shield Cleared (Screen Safety Recheck Passed)",
                detail = "User-requested safety check confirmed safe content in $packageName ($reasonDetail).",
                packageName = packageName
            )
        )
        clearActiveMetadata()
        EventBridge.emitProtectionStateChanged(getActivitySummary(context))
    }

    fun onManualSafetyRecheckStillUnsafe(statusMessage: String) {
        overlayController?.setCheckSafetyFeedback(
            checking = false,
            statusText = statusMessage
        )
    }

    private fun handleOpenCoolOff(reason: ProtectionReason) {
        val ctx = appContext ?: return
        val targetPkg = reason.packageName.ifBlank {
            ScreenGuardAccessibilityService.currentForegroundPackage
        }
        launchCoolOffFlow(
            ctx = ctx,
            targetPkg = targetPkg,
            appLabel = reason.appLabel,
            isEscalated = reason.isCoolOffEscalated,
            requestedDurationMinutes = null,
            forceNewSession = false,
            appAlreadyClosed = false
        )
    }

    /**
     * Opens the unbypassable Protective Guard In-Overlay Cool-Off Room directly (e.g. from Settings).
     * Falls back to [CoolOffActivity] only if neither Accessibility Overlay nor System Alert Window is available.
     */
    fun openCoolOffOverlayDirectly(
        context: Context,
        requestedDurationMinutes: Int? = null,
        forceNewSession: Boolean = false
    ) {
        init(context)
        val canAttachOverlay = ScreenGuardAccessibilityService.getActiveInstance() != null ||
            (android.os.Build.VERSION.SDK_INT >= android.os.Build.VERSION_CODES.M &&
                android.provider.Settings.canDrawOverlays(context))
        if (canAttachOverlay) {
            suppressHideOnAppSwitchUntilMs = System.currentTimeMillis() + 2000L
            overlayController?.showInOverlayCoolOffSession(
                durationMinutes = requestedDurationMinutes,
                forceNew = forceNewSession,
                onFinishedAndClose = {
                    clearActiveMetadata()
                    EventBridge.emitProtectionStateChanged(getActivitySummary(context))
                }
            )
            EventBridge.emitProtectionStateChanged(getActivitySummary(context))
        } else {
            CoolOffActivity.launch(
                context = context,
                durationMinutes = requestedDurationMinutes,
                forceNewSession = forceNewSession
            )
        }
    }

    /**
     * Launches the mandatory 5-minute Cool-Off Room before pausing protection or
     * unlocking Uninstall Protection (when Lock for Life is not enabled).
     */
    fun openPauseUnlockCoolOffGateOverlay(
        context: Context,
        purpose: String
    ) {
        init(context)
        CoolOffGateManager.setGatePurpose(context, purpose)
        val canAttachOverlay = ScreenGuardAccessibilityService.getActiveInstance() != null ||
            (android.os.Build.VERSION.SDK_INT >= android.os.Build.VERSION_CODES.M &&
                android.provider.Settings.canDrawOverlays(context))
        if (canAttachOverlay) {
            suppressHideOnAppSwitchUntilMs = System.currentTimeMillis() + 2000L
            overlayController?.showInOverlayCoolOffSession(
                durationMinutes = CoolOffGateManager.REQUIRED_COOL_OFF_MINUTES,
                forceNew = true,
                isPauseUnlockGate = true,
                onCancelGate = {
                    clearActiveMetadata()
                    EventBridge.emitProtectionStateChanged(getActivitySummary(context))
                    EventBridge.emitAccountabilityStatus(AccountabilityManager.getStatus(context))
                },
                onFinishedAndClose = {
                    clearActiveMetadata()
                    EventBridge.emitProtectionStateChanged(getActivitySummary(context))
                    EventBridge.emitAccountabilityStatus(AccountabilityManager.getStatus(context))
                }
            )
            EventBridge.emitProtectionStateChanged(getActivitySummary(context))
        } else {
            CoolOffActivity.launch(
                context = context,
                durationMinutes = CoolOffGateManager.REQUIRED_COOL_OFF_MINUTES,
                forceNewSession = true,
                isPauseUnlockGate = true
            )
        }
    }

    /**
     * Shuts down the offending app cleanly (BACK -> BACK -> HOME -> killBackgroundProcesses so
     * Picture-in-Picture never spawns and the app doesn't stay minimized playing in the background),
     * and IMMEDIATELY enters the unbypassable Protective Guard In-Overlay Cool-Off Room as the
     * default Cool-Off experience (cannot be swiped away or boycotted via Recents/Home).
     */
    private fun launchCoolOffFlow(
        ctx: Context,
        targetPkg: String,
        appLabel: String,
        isEscalated: Boolean,
        requestedDurationMinutes: Int?,
        forceNewSession: Boolean,
        appAlreadyClosed: Boolean
    ) {
        decisionEngine.resetAll()
        suppressHideOnAppSwitchUntilMs = System.currentTimeMillis() + 3000L

        // 1. Immediately transition our unbypassable Protective Guard overlay into the Cool-Off Room
        overlayController?.showInOverlayCoolOffSession(
            durationMinutes = requestedDurationMinutes,
            forceNew = forceNewSession,
            onFinishedAndClose = {
                clearActiveMetadata()
                EventBridge.emitProtectionStateChanged(getActivitySummary(ctx))
            }
        )

        // 2. Behind the opaque Cool-Off Room overlay, terminate any active PiP window AND shut down
        //    the offending app so nothing lingers when Cool-Off finishes.
        val service = ScreenGuardAccessibilityService.getActiveInstance()
        val hasPipActive = targetPkg == "pip_overlay" ||
            (service != null && ActiveWindowResolver.hasPictureInPictureWindow(service))
        if (hasPipActive) {
            suppressHideOnAppSwitchUntilMs = System.currentTimeMillis() + 5_000L
            PipDismissController.dismissActivePipWindows(
                context = ctx,
                service = service,
                overlayController = overlayController,
                extraTargetPackages = listOf(targetPkg)
            ) {
                if (!appAlreadyClosed) {
                    closeAndShutdownUnderlyingApp(ctx, targetPkg)
                }
            }
        } else if (!appAlreadyClosed) {
            closeAndShutdownUnderlyingApp(ctx, targetPkg)
        }

        LocalStorage.appendActivityLog(
            ctx,
            ActivityLogRecord(
                type = "SERVICE_STATE",
                title = if (isEscalated) {
                    "Entered Protective Cool-Off Room (Escalated)"
                } else {
                    "Entered Protective Cool-Off Room"
                },
                detail = "Closed and shut down $appLabel ($targetPkg) and opened unbypassable Protective Cool-Off Room${if (requestedDurationMinutes != null) " (${requestedDurationMinutes}m)" else ""}.",
                packageName = targetPkg
            )
        )

        EventBridge.emitProtectionStateChanged(getActivitySummary(ctx))
    }

    /**
     * Multi-step clean shutdown for the offending app while our opaque shield stays on screen:
     * 1. BACK #1 (0ms): Closes fullscreen video players/lightboxes so Android PiP NEVER spawns.
     * 2. BACK #2 (110ms): Exits the offending profile/page inside the app.
     * 3. HOME (220ms): Exits the app to the launcher.
     * 4. killBackgroundProcesses (380ms & 700ms): Terminates the background process cleanly.
     */
    private fun closeAndShutdownUnderlyingApp(ctx: Context, targetPkg: String) {
        PipAndMediaBlocker.pauseActiveMediaAndPip(ctx)
        if (targetPkg.isBlank() || targetPkg == "None" || targetPkg == SELF_PACKAGE) {
            PipAndMediaBlocker.killCandidatePipPackages(ctx)
            return
        }
        val service = ScreenGuardAccessibilityService.getActiveInstance()
        if (service != null) {
            try {
                service.performGlobalAction(AccessibilityService.GLOBAL_ACTION_BACK)
            } catch (_: Exception) {
            }
            mainHandler.postDelayed({
                try {
                    ScreenGuardAccessibilityService.getActiveInstance()
                        ?.performGlobalAction(AccessibilityService.GLOBAL_ACTION_BACK)
                } catch (_: Exception) {
                }
            }, 110L)
            mainHandler.postDelayed({
                try {
                    ScreenGuardAccessibilityService.getActiveInstance()
                        ?.performGlobalAction(AccessibilityService.GLOBAL_ACTION_HOME)
                } catch (_: Exception) {
                }
            }, 220L)
        }

        val killTask = Runnable {
            try {
                val am = ctx.getSystemService(Context.ACTIVITY_SERVICE) as? ActivityManager
                am?.killBackgroundProcesses(targetPkg)
                PipAndMediaBlocker.killCandidatePipPackages(ctx)
            } catch (_: Exception) {
            }
        }
        mainHandler.postDelayed(killTask, 380L)
        mainHandler.postDelayed(killTask, 700L)
    }

    private fun handleOpenScripture(reason: ProtectionReason, verse: MinistryBibleVerse) {
        val ctx = appContext ?: return
        val targetPkg = reason.packageName.ifBlank {
            ScreenGuardAccessibilityService.currentForegroundPackage
        }
        val service = ScreenGuardAccessibilityService.getActiveInstance()
        val hasPipActive = targetPkg == "pip_overlay" ||
            (service != null && ActiveWindowResolver.hasPictureInPictureWindow(service))
        if (hasPipActive) {
            suppressHideOnAppSwitchUntilMs = System.currentTimeMillis() + 4_500L
            PipDismissController.dismissActivePipWindows(
                context = ctx,
                service = service,
                overlayController = overlayController,
                extraTargetPackages = listOf(targetPkg)
            ) {
                overlayController?.hideProtection()
                decisionEngine.resetAll()
                clearActiveMetadata()
                LocalStorage.recordReturnToSafetyClicked(ctx)
                BibleVerseRepository.openScriptureInBibleAppOrWeb(ctx, verse)
                EventBridge.emitProtectionStateChanged(getActivitySummary(ctx))
            }
            return
        }

        overlayController?.hideProtection()
        decisionEngine.resetAll()
        clearActiveMetadata()
        LocalStorage.recordReturnToSafetyClicked(ctx)

        // Exit the offending post/screen in the background before opening the Bible app / Bible.com
        if (service != null && targetPkg != SELF_PACKAGE) {
            try {
                service.performGlobalAction(AccessibilityService.GLOBAL_ACTION_BACK)
            } catch (_: Exception) {
            }
        }

        BibleVerseRepository.openScriptureInBibleAppOrWeb(ctx, verse)

        LocalStorage.appendActivityLog(
            ctx,
            ActivityLogRecord(
                type = "SERVICE_STATE",
                title = "Opened Scripture (${verse.reference})",
                detail = "User expanded ${verse.reference} on Bible App / Bible.com from protective shield over ${reason.appLabel}.",
                packageName = targetPkg
            )
        )

        EventBridge.emitProtectionStateChanged(getActivitySummary(ctx))
    }

    /**
     * Exits the offending post/video in the underlying app and navigates the user directly
     * to the Home page of the Screen Guard application.
     */
    private fun navigateToApplicationHomePage(context: Context, packageName: String) {
        // Open the Home page of the Screen Guard application (app already closed via GLOBAL_ACTION_HOME)
        val launchCtx = ScreenGuardAccessibilityService.getActiveInstance() ?: context
        try {
            val sgHome = Intent(launchCtx, MainActivity::class.java).apply {
                putExtra("navigateToTab", "HOME")
                addFlags(
                    Intent.FLAG_ACTIVITY_NEW_TASK or
                        Intent.FLAG_ACTIVITY_CLEAR_TOP or
                        Intent.FLAG_ACTIVITY_SINGLE_TOP
                )
            }
            launchCtx.startActivity(sgHome)
        } catch (_: Exception) {
        }
    }

    /**
     * Shared intervention entry point for the optional Behavioural Protection (Doomscroll) engine.
     *
     * Priority & Conflict Rules (Section 10):
     * - Visual explicit/suggestive protection ALWAYS takes priority; if a visual shield is visible,
     *   behavioural interventions never overwrite or dismiss it.
     * - Prevents duplicate overlay launches and never creates a competing overlay surface.
     */
    fun requestBehaviouralIntervention(
        context: Context,
        packageName: String,
        appLabel: String,
        level: DoomscrollInterventionLevel,
        riskScore: Int,
        activeDurationMinutes: Int,
        videoCount: Int,
        explanation: String
    ): Boolean {
        init(context)
        if (level == DoomscrollInterventionLevel.NONE) return false

        synchronized(lock) {
            if (overlayController?.isVisible() == true) {
                // Never interfere with active visual content protection or duplicate an active doomscroll overlay
                if (activeInterventionSource == InterventionSource.VISUAL_CONTENT) return false
                if (activeInterventionSource == InterventionSource.DOOMSCROLL_CRITICAL) return false
                if (activeInterventionSource == InterventionSource.DOOMSCROLL_STRONG &&
                    level != DoomscrollInterventionLevel.COOL_OFF_CRITICAL
                ) return false
                if (activeInterventionSource == InterventionSource.DOOMSCROLL_GENTLE &&
                    level == DoomscrollInterventionLevel.GENTLE_REMINDER
                ) return false
            }

            val source = when (level) {
                DoomscrollInterventionLevel.GENTLE_REMINDER -> InterventionSource.DOOMSCROLL_GENTLE
                DoomscrollInterventionLevel.STRONG_INTERVENTION -> InterventionSource.DOOMSCROLL_STRONG
                DoomscrollInterventionLevel.COOL_OFF_CRITICAL -> InterventionSource.DOOMSCROLL_CRITICAL
                DoomscrollInterventionLevel.NONE -> return false
            }

            val friendlyApp = appLabel.ifBlank { packageName }
            val metaText = buildString {
                append(friendlyApp)
                if (activeDurationMinutes > 0) append(" · ${activeDurationMinutes}m scrolling")
                if (videoCount > 0) append(" · $videoCount videos")
                append(" · Risk $riskScore/100")
            }

            val reason = ProtectionReason(
                packageName = packageName,
                appLabel = friendlyApp,
                windowId = ScreenGuardAccessibilityService.currentWindowId,
                triggerCategory = "DOOMSCROLL_${level.name}",
                confidence = (riskScore / 100f).coerceIn(0f, 1f),
                smoothedConfidence = (riskScore / 100f).coerceIn(0f, 1f),
                consecutiveConfirmations = 1,
                requiredConfirmations = 1,
                sensitivityMode = ProtectionSensitivityMode.STRICT,
                allowManualDismiss = (level == DoomscrollInterventionLevel.GENTLE_REMINDER),
                overlayState = OverlayState.PROTECTED,
                isCoolOffEscalated = (level == DoomscrollInterventionLevel.COOL_OFF_CRITICAL),
                recentTriggerCount = 1,
                interventionSource = source,
                customContextMeta = metaText
            )

            activeProtectedPackage = packageName
            activeProtectedAppLabel = friendlyApp
            activeTriggerCategory = reason.triggerCategory
            activeConfidence = reason.confidence
            activeInterventionSource = source

            overlayController?.showProtection(reason)
        }

        LocalStorage.appendActivityLog(
            context,
            ActivityLogRecord(
                type = "SERVICE_STATE",
                title = "Behavioural Protection (${level.name.replace('_', ' ')})",
                detail = "$appLabel ($packageName) · Risk $riskScore/100 · $explanation",
                packageName = packageName,
                category = "DOOMSCROLL",
                confirmedIntervention = true
            )
        )
        EventBridge.emitProtectionStateChanged(getActivitySummary(context))
        return true
    }

    private fun handleManualDismiss(reason: ProtectionReason) {
        val ctx = appContext ?: return
        overlayController?.hideProtection()
        if (reason.interventionSource == InterventionSource.DOOMSCROLL_GENTLE) {
            clearActiveMetadata()
            BehaviouralProtectionCoordinator.onUserContinuedFromGentleReminder(ctx)
            EventBridge.emitProtectionStateChanged(getActivitySummary(ctx))
            return
        }
        decisionEngine.onUserDismissedOverlay(reason.packageName)
        clearActiveMetadata()
        LocalStorage.recordProtectionDismissed(ctx)

        val prefs = LocalStorage.getPreferences(ctx)
        LocalStorage.appendActivityLog(
            ctx,
            ActivityLogRecord(
                type = "SERVICE_STATE",
                title = "Protective Overlay Dismissed by User",
                detail = "User dismissed overlay for ${reason.appLabel} (${reason.packageName}) · ${prefs.dismissCooldownSeconds}s cooldown active.",
                packageName = reason.packageName
            )
        )

        EventBridge.emitProtectionStateChanged(getActivitySummary(ctx))
    }

    private fun formatVisualBlockReason(
        result: ClassificationResult,
        decision: ProtectionDecision
    ): String {
        val pct = (decision.rawConfidence.coerceIn(0f, 1f) * 100f).toInt()
        if (result.modelVersion == ProtectionDecisionEngine.DETERMINISTIC_URL_MODEL_VERSION ||
            result.modelVersion == "multimodal-domain-fastpath"
        ) {
            return "Blocked adult account / link"
        }
        val cat = decision.triggerCategory.uppercase()
        return when {
            result.hentaiScore >= 0.46f -> "Explicit animated / hentai ($pct%)"
            cat == "SEXUAL_ACTIVITY" -> "Explicit sexual activity ($pct%)"
            cat == "NUDITY" -> "High nudity ($pct%)"
            cat == "EXPLICIT" && result.pornScore >= 0.65f -> "High porn / explicit ($pct%)"
            cat == "EXPLICIT" -> "Explicit content ($pct%)"
            cat == "SUGGESTIVE" -> "Suggestive / thirst trap ($pct%)"
            else -> "Blocked content ($pct%)"
        }
    }

    private fun clearActiveMetadata() {
        activeProtectedPackage = "None"
        activeProtectedWindowId = -1
        activeTriggerModelVersion = ""
        activeProtectedAppLabel = "None"
        activeTriggerCategory = "NONE"
        activeConfidence = 0f
        activeInterventionSource = InterventionSource.VISUAL_CONTENT
    }
}
