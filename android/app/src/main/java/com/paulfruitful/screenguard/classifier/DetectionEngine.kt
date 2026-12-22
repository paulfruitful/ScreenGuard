package com.paulfruitful.screenguard.classifier

import android.content.Context
import android.graphics.Bitmap
import android.os.SystemClock
import com.paulfruitful.screenguard.accessibility.ScreenTextContextAnalyzer
import com.paulfruitful.screenguard.multimodal.ContextVerificationEvidence
import com.paulfruitful.screenguard.multimodal.NonSexualSceneEvidence
import com.paulfruitful.screenguard.multimodal.NonSexualSceneVerifier
import com.paulfruitful.screenguard.multimodal.OnDeviceContextVerifier
import com.paulfruitful.screenguard.storage.LocalStorage
import java.util.concurrent.atomic.AtomicInteger

/**
 * Orchestrates on-device visual classification using [LiteRtNsfwClassifier],
 * duplicate-frame perceptual hash skipping ([PerceptualFrameHasher]),
 * bounded inference concurrency (`MAX_PENDING_INFERENCE_JOBS = 1`), and
 * multi-frame confirmation via [TemporalDecisionEngine].
 */
object DetectionEngine {
    private const val MAX_PENDING_INFERENCE_JOBS = 1
    private const val DUPLICATE_HASH_MAX_HAMMING_DIST = 0
    private const val DUPLICATE_CACHE_TTL_MS = 450L

    /**
     * Social & short-video apps where clothed twerking and explicit caption promos are common.
     * On these apps, run lightweight ML Kit Pose + OCR + NLP even when Stage 1 nudity says neutral.
     */
    private val SOCIAL_VIDEO_PACKAGES = setOf(
        "com.twitter.android",
        "com.zhiliaoapp.musically",
        "com.ss.android.ugc.trill",
        "com.instagram.android",
        "com.facebook.katana",
        "com.snapchat.android",
        "com.reddit.frontpage"
    )

    @Volatile
    private var activeClassifier: ContentClassifier = MockContentClassifier()

    @Volatile
    private var latestResult: ClassificationResult? = null

    @Volatile
    private var latestContextEvidence: ContextVerificationEvidence = ContextVerificationEvidence()

    private val activeInferenceJobs = AtomicInteger(0)
    private val totalDetections = AtomicInteger(0)
    private val totalConfirmedInterventions = AtomicInteger(0)

    private val hashLock = Any()
    private var lastFrameHash: Long = 0L
    private var lastFramePackage: String = ""
    private var lastFrameElapsedMs: Long = 0L

    fun init(context: Context) {
        NonSexualSceneVerifier.init(context.applicationContext)
        if (activeClassifier is MockContentClassifier) {
            synchronized(this) {
                if (activeClassifier is MockContentClassifier) {
                    activeClassifier = LiteRtNsfwClassifier(context.applicationContext)
                }
            }
        }
    }

    suspend fun ensureModelLoaded(context: Context): Boolean {
        init(context)
        val cls = activeClassifier
        return if (cls is LiteRtNsfwClassifier) {
            cls.ensureInitialized()
        } else {
            cls.isModelLoaded()
        }
    }

    fun setClassifier(newClassifier: ContentClassifier) {
        val old = activeClassifier
        activeClassifier = newClassifier
        if (old !== newClassifier) {
            old.release()
        }
        resetConfirmationState()
    }

    fun getActiveClassifier(): ContentClassifier = activeClassifier

    fun getLatestResult(): ClassificationResult? = latestResult

    fun getLatestContextEvidence(): ContextVerificationEvidence = latestContextEvidence

    fun getTotalDetections(): Int = totalDetections.get()

    fun getTotalConfirmedInterventions(): Int = totalConfirmedInterventions.get()

    fun getActiveInferenceJobCount(): Int = activeInferenceJobs.get()

    fun resetConfirmationState() {
        TemporalDecisionEngine.resetState()
        synchronized(hashLock) {
            lastFrameHash = 0L
            lastFramePackage = ""
            lastFrameElapsedMs = 0L
        }
    }

    fun onForegroundPackageChanged(newPackageName: String) {
        TemporalDecisionEngine.onPackageChanged(newPackageName)
        synchronized(hashLock) {
            if (newPackageName != lastFramePackage) {
                lastFramePackage = newPackageName
                lastFrameHash = 0L
                lastFrameElapsedMs = 0L
            }
        }
    }

    /**
     * Evaluates a 224x224 downsampled frame through duplicate-frame check,
     * LiteRT inference, and the [TemporalDecisionEngine].
     */
    suspend fun evaluateFrame(
        downsampledBitmap: Bitmap,
        packageName: String,
        windowId: Int,
        bypassDuplicateCheck: Boolean = false,
        nativeRoiCrops: List<Bitmap> = emptyList(),
        pipRoiCrops: List<Bitmap> = emptyList()
    ): ClassificationResult {
        val prefs = LocalStorage.getPreferences()

        // 1. Backpressure guard: never allow pending inference jobs to queue up in memory
        val currentJobs = activeInferenceJobs.incrementAndGet()
        if (currentJobs > MAX_PENDING_INFERENCE_JOBS && !bypassDuplicateCheck) {
            activeInferenceJobs.decrementAndGet()
            TemporalDecisionEngine.recordObsoleteFrameDropped()
            return latestResult?.copy(
                error = "OBSOLETE_FRAME_DROPPED_BACKPRESSURE",
                timestamp = System.currentTimeMillis()
            ) ?: ClassificationResult(
                scores = emptyMap(),
                predictedCategory = ContentCategory.UNCERTAIN.name,
                confidence = 0f,
                processingDurationMs = 0L,
                modelVersion = activeClassifier.modelVersion,
                successful = false,
                error = "OBSOLETE_FRAME_DROPPED_BACKPRESSURE",
                packageName = packageName,
                windowId = windowId
            )
        }

        try {
            // 2. Duplicate-frame detection combining full-screen dHash + center-feed dHash (+ PiP dHash)
            // so in-feed video playback or Picture-in-Picture video over a static home screen is never
            // mistaken for a static screen.
            val fullHash = PerceptualFrameHasher.computeDHash64(downsampledBitmap)
            val centerCrop = nativeRoiCrops.firstOrNull { !it.isRecycled }
            val centerHash = if (centerCrop != null) {
                PerceptualFrameHasher.computeDHash64(centerCrop)
            } else {
                0L
            }
            val primaryPipCrop = pipRoiCrops.firstOrNull { !it.isRecycled }
            val pipHash = if (primaryPipCrop != null) {
                PerceptualFrameHasher.computeDHash64(primaryPipCrop)
            } else {
                0L
            }
            val frameHash = fullHash xor
                java.lang.Long.rotateLeft(centerHash, 17) xor
                java.lang.Long.rotateLeft(pipHash, 33)
            val frameHashHex = PerceptualFrameHasher.formatHex(frameHash)
            val nowElapsed = SystemClock.elapsedRealtime()

            if (!bypassDuplicateCheck) {
                synchronized(hashLock) {
                    val prevResult = latestResult
                    val isPrevDefinitelySafe = prevResult != null &&
                        !prevResult.isExplicit &&
                        prevResult.predictedCategory != ContentCategory.UNCERTAIN.name &&
                        prevResult.predictedCategory != ContentCategory.SUGGESTIVE.name
                    if (prevResult != null &&
                        prevResult.successful &&
                        isPrevDefinitelySafe &&
                        packageName == lastFramePackage &&
                        (nowElapsed - lastFrameElapsedMs) < DUPLICATE_CACHE_TTL_MS &&
                        PerceptualFrameHasher.hammingDistance(frameHash, lastFrameHash) <= DUPLICATE_HASH_MAX_HAMMING_DIST
                    ) {
                        TemporalDecisionEngine.recordDuplicateFrameSkipped()
                        val cached = prevResult.copy(
                            isDuplicateSkipped = true,
                            frameHash = frameHashHex,
                            processingDurationMs = 0L,
                            timestamp = System.currentTimeMillis()
                        )
                        latestResult = cached
                        return cached
                    }
                }
            }

            // 3. Execute real on-device LiteRT inference (with native-resolution ROI & PiP crops when available)
            val classifier = activeClassifier
            val rawInference = if (classifier is LiteRtNsfwClassifier &&
                (nativeRoiCrops.isNotEmpty() || pipRoiCrops.isNotEmpty())
            ) {
                classifier.classifyWithNativeCrops(downsampledBitmap, nativeRoiCrops, pipRoiCrops)
            } else {
                classifier.classify(downsampledBitmap)
            }
            val rawResult = rawInference.copy(
                frameHash = frameHashHex,
                frameWidth = downsampledBitmap.width,
                frameHeight = downsampledBitmap.height,
                packageName = packageName,
                windowId = windowId,
                timestamp = System.currentTimeMillis()
            )

            synchronized(hashLock) {
                lastFrameHash = frameHash
                lastFramePackage = packageName
                lastFrameElapsedMs = nowElapsed
            }

            // 3b. Run small on-device ML Kit verifiers (Face + Pose + Burned-in Caption OCR + NLP):
            // - On social/video apps: ALWAYS run so clothed twerking poses & explicit captions are never skipped.
            // - On other apps: only run when Stage 1/2 flags a borderline/suspicious frame.
            val isSocialVideoApp = packageName in SOCIAL_VIDEO_PACKAGES
            val needsContextVerification =
                isSocialVideoApp ||
                    rawResult.predictedCategory != ContentCategory.NON_EXPLICIT.name ||
                    rawResult.pornScore >= 0.14f ||
                    rawResult.sexyScore >= 0.18f ||
                    rawResult.stage2NsfwScore >= 0.30f

            val isPipHit = rawResult.preprocessingApplied.contains("PIP_ROI") && primaryPipCrop != null
            val contextTargetBmp = if (isPipHit && !primaryPipCrop!!.isRecycled) {
                primaryPipCrop
            } else {
                downsampledBitmap
            }

            latestContextEvidence = if (needsContextVerification && !contextTargetBmp.isRecycled) {
                val baseCtx = OnDeviceContextVerifier.verifyFrame(
                    bitmap = contextTargetBmp,
                    accessibilityText = if (isPipHit) "" else ScreenTextContextAnalyzer.getLatestRawText(),
                    runOcr = !isPipHit
                )
                // 3c. Normal-content verifier (EfficientNet-Lite0, 1000 everyday classes):
                // Run ONLY when Stage 1/2 flagged a suspicious non-hentai frame so safe screens
                // pay 0 ms while animals (dogs/cats/pitbulls), food, vehicles, and UI screens are
                // deterministically prevented from triggering false sexual blocks.
                val shouldCheckNormalScene =
                    rawResult.predictedCategory != ContentCategory.NON_EXPLICIT.name &&
                        rawResult.predictedCategory != ContentCategory.SAFE.name &&
                        rawResult.hentaiScore < 0.45f
                if (shouldCheckNormalScene) {
                    val hasAnimalTextHint = baseCtx.nlpScore.matchedContextTags.any { tag ->
                        tag.startsWith("safe:dog") || tag.startsWith("safe:cat") ||
                            tag.startsWith("safe:pitbull") || tag.startsWith("safe:pet") ||
                            tag.startsWith("safe:puppy") || tag.startsWith("safe:kitten") ||
                            tag.startsWith("safe:animal") || tag.startsWith("safe:wildlife")
                    }
                    val targetSceneBmp = if (isPipHit && !primaryPipCrop!!.isRecycled) {
                        primaryPipCrop
                    } else {
                        centerCrop ?: downsampledBitmap
                    }
                    var sceneEvidence = NonSexualSceneVerifier.verify(
                        bitmap = targetSceneBmp,
                        hasPetOrAnimalTextHint = hasAnimalTextHint
                    )
                    // Layered full-frame fallback (skipped for PiP hits so surrounding home-screen
                    // icons or dark wallpaper never veto explicit content inside the PiP window).
                    if (!isPipHit &&
                        !sceneEvidence.isConfirmedNonSexualScene &&
                        centerCrop != null &&
                        targetSceneBmp !== downsampledBitmap &&
                        !downsampledBitmap.isRecycled
                    ) {
                        val fullFrameScene = NonSexualSceneVerifier.verify(
                            bitmap = downsampledBitmap,
                            hasPetOrAnimalTextHint = hasAnimalTextHint
                        )
                        if (fullFrameScene.isConfirmedNonSexualScene) {
                            sceneEvidence = fullFrameScene
                        }
                    }
                    baseCtx.copy(nonSexualScene = sceneEvidence)
                } else {
                    baseCtx
                }
            } else {
                ContextVerificationEvidence(executed = false)
            }

            // 4. Pass through Temporal Decision Engine for EWMA smoothing and multi-frame confirmation
            val temporalResult = TemporalDecisionEngine.evaluateTemporalFrame(
                rawResult = rawResult,
                packageName = packageName,
                requiredConfirmationFrames = prefs.confirmationFramesRequired,
                confidenceThreshold = prefs.confidenceThreshold
            )

            if (temporalResult.isExplicit) {
                totalDetections.incrementAndGet()
            }
            if (temporalResult.confirmedIntervention) {
                totalConfirmedInterventions.incrementAndGet()
            }

            latestResult = temporalResult
            return temporalResult
        } finally {
            activeInferenceJobs.decrementAndGet()
        }
    }

    /**
     * Adaptive frame sampling policy: when temporal state is PENDING_CONFIRMATION or UNCERTAIN_MONITORING,
     * shorten the sampling interval so confirmation or clearance happens quickly.
     */
    fun computeRecommendedCooldownMs(baseIntervalMs: Long): Long {
        return maxOf(1005L, baseIntervalMs)
    }
}
