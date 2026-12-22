package com.paulfruitful.screenguard.protection

import android.os.SystemClock
import com.paulfruitful.screenguard.classifier.ClassificationResult
import com.paulfruitful.screenguard.classifier.ContentCategory
import com.paulfruitful.screenguard.classifier.PerceptualFrameHasher
import com.paulfruitful.screenguard.multimodal.ContextVerificationEvidence
import com.paulfruitful.screenguard.multimodal.FusedMultimodalDecision

enum class ProactiveShieldAction {
    CAST_SHIELD,
    HOLD_AND_VERIFY,
    SAFE_DO_NOT_CAST
}

data class ProactiveShieldVerdict(
    val action: ProactiveShieldAction,
    val reason: String
)

/**
 * Proactive Shield Safety Gate:
 *
 * Evaluates every suspicious frame BEFORE the Protective Shield is cast to decide
 * whether casting is genuinely justified (`CAST_SHIELD`), whether the signal is too
 * ambiguous/single-model (`HOLD_AND_VERIFY`), or whether proactive safety evidence
 * confirms the screen is safe (`SAFE_DO_NOT_CAST`).
 *
 * Also remembers recently cleared safe frames (from the "Check Screen Safety" button
 * or behind-shield auto-recovery) for a short window so the shield never immediately
 * re-casts on the exact same verified-safe screen.
 */
object ProactiveShieldGate {

    private const val CLEARED_FRAME_TTL_MS = 15_000L
    private const val CLEARED_FRAME_MAX_HAMMING = 6

    private val lock = Any()
    private var clearedPackage: String = ""
    private var clearedFrameHash: Long = 0L
    private var hasClearedFrameHash: Boolean = false
    private var clearedAtElapsedMs: Long = 0L

    fun recordClearedSafeFrame(
        packageName: String,
        frameHashHex: String,
        nowElapsedMs: Long = SystemClock.elapsedRealtime()
    ) {
        if (packageName.isBlank()) return
        val parsed = parseHashOrNull(frameHashHex)
        synchronized(lock) {
            clearedPackage = packageName
            clearedFrameHash = parsed ?: 0L
            hasClearedFrameHash = parsed != null
            clearedAtElapsedMs = nowElapsedMs
        }
    }

    fun clearMemory() {
        synchronized(lock) {
            clearedPackage = ""
            clearedFrameHash = 0L
            hasClearedFrameHash = false
            clearedAtElapsedMs = 0L
        }
    }

    fun isRecentlyClearedSafeFrame(
        packageName: String,
        frameHashHex: String,
        nowElapsedMs: Long = SystemClock.elapsedRealtime()
    ): Boolean = synchronized(lock) {
        if (clearedPackage.isEmpty() || clearedPackage != packageName) return false
        if (!hasClearedFrameHash) return false
        val elapsed = nowElapsedMs - clearedAtElapsedMs
        if (elapsed < 0L || elapsed > CLEARED_FRAME_TTL_MS) {
            return false
        }
        val candidate = parseHashOrNull(frameHashHex) ?: return false
        PerceptualFrameHasher.hammingDistance(candidate, clearedFrameHash) <= CLEARED_FRAME_MAX_HAMMING
    }

    /**
     * Proactively decides whether to cast the Protective Shield, hold for another
     * verification frame, or treat the screen as safe.
     */
    fun evaluatePreCast(
        result: ClassificationResult,
        fused: FusedMultimodalDecision,
        contextEvidence: ContextVerificationEvidence,
        packageName: String,
        nowElapsedMs: Long = SystemClock.elapsedRealtime()
    ): ProactiveShieldVerdict {
        // 1. If fusion already suppressed/cleared the frame (including text/account/link-only
        //    signals without visual corroboration), NEVER cast the shield.
        if (fused.dialogueOnlySuppressed ||
            !fused.shouldIntervene ||
            fused.finalCategory == ContentCategory.NON_EXPLICIT.name ||
            fused.finalCategory == ContentCategory.SAFE.name
        ) {
            return ProactiveShieldVerdict(
                action = ProactiveShieldAction.SAFE_DO_NOT_CAST,
                reason = fused.fusionExplanation.ifBlank { "Fusion confirmed safe content" }
            )
        }

        // 2. Do not immediately re-cast on a frame that the user/verifier just confirmed safe
        // (unless dual-model explicit confidence is overwhelmingly high >= 0.90 on both stages).
        val overwhelmingDualExplicit =
            result.pornScore >= 0.90f && result.stage2Triggered && result.stage2NsfwScore >= 0.85f
        if (!overwhelmingDualExplicit &&
            result.frameHash.isNotBlank() &&
            isRecentlyClearedSafeFrame(packageName, result.frameHash, nowElapsedMs)
        ) {
            return ProactiveShieldVerdict(
                action = ProactiveShieldAction.SAFE_DO_NOT_CAST,
                reason = "Recently verified safe screen (perceptual hash match)"
            )
        }

        // 3. Preserve clothed pose multimodal detections (already gated by 3-frame confirmation).
        if (fused.primaryModality == "POSE_MULTIMODAL") {
            return ProactiveShieldVerdict(
                action = ProactiveShieldAction.CAST_SHIELD,
                reason = "Clothed suggestive pose confirmed"
            )
        }

        // 4. Explicit animated hentai bypasses Stage 2 ResNet-50 (which is trained on real photos).
        if (result.hentaiScore >= 0.58f) {
            return ProactiveShieldVerdict(
                action = ProactiveShieldAction.CAST_SHIELD,
                reason = "Explicit animated/hentai signal (${"%.0f".format(result.hentaiScore * 100)}%)"
            )
        }

        val nlp = contextEvidence.nlpScore
        val hasAdultAccountOrLinkBoost =
            nlp.adultAccountOrLinkDetected ||
                nlp.explicitPornDomainDetected ||
                fused.corroboratingModalities.contains("ADULT_ACCOUNT_OR_LINK_BOOST")
        val hasExplicitOrSuggestiveText =
            hasAdultAccountOrLinkBoost ||
                nlp.explicitSexualProb >= 0.50f ||
                nlp.suggestivePromoProb >= 0.50f

        // 5. Proactive flat/dark UI or cool non-human screen veto (unless dual-model explicit)
        val heuristics = contextEvidence.safeHeuristics
        if (heuristics.executed &&
            heuristics.isConfirmedSafeUiOrCoolScene &&
            !(result.pornScore >= 0.85f && result.stage2Triggered && result.stage2NsfwScore >= 0.78f) &&
            !(hasAdultAccountOrLinkBoost && result.pornScore >= 0.55f && result.stage2Triggered && result.stage2NsfwScore >= 0.50f)
        ) {
            return ProactiveShieldVerdict(
                action = ProactiveShieldAction.SAFE_DO_NOT_CAST,
                reason = "Proactive flat/dark UI or cool non-human screen guard"
            )
        }

        // 6. Proactive text-dense UI / article / chat screen veto
        val isTextDenseSafeUi =
            contextEvidence.executed &&
                contextEvidence.ocrBlockCount >= 5 &&
                contextEvidence.ocrCharCount >= 55 &&
                !(result.pornScore >= 0.82f && result.stage2Triggered && result.stage2NsfwScore >= 0.75f) &&
                !(hasAdultAccountOrLinkBoost && result.pornScore >= 0.60f && result.stage2Triggered && result.stage2NsfwScore >= 0.55f)
        if (isTextDenseSafeUi) {
            return ProactiveShieldVerdict(
                action = ProactiveShieldAction.SAFE_DO_NOT_CAST,
                reason = "Proactive text-dense chat/article UI guard (${contextEvidence.ocrBlockCount} blocks)"
            )
        }

        // 7. Proactive Dual-Model Disagreement Guard (eliminates single-model MobileNetV2 hallucinations):
        // When Stage 2 (Yahoo OpenNSFW ResNet-50) strongly says SFW (< 0.32) and there is no
        // strong clothed-sexy or adult-account/link + visual corroboration, do NOT cast the shield!
        if (result.stage2Triggered) {
            val stage2StronglySafe = result.stage2NsfwScore < 0.32f
            val stage2ModeratelySafe = result.stage2NsfwScore < 0.48f
            val strongClothedSexy = result.sexyScore >= 0.84f ||
                (hasExplicitOrSuggestiveText && result.sexyScore >= 0.55f)

            if (stage2StronglySafe && !strongClothedSexy &&
                !(hasAdultAccountOrLinkBoost && (result.pornScore >= 0.55f || result.sexyScore >= 0.42f))
            ) {
                return ProactiveShieldVerdict(
                    action = ProactiveShieldAction.SAFE_DO_NOT_CAST,
                    reason = "Stage 2 ResNet-50 confirmed SFW (s2=${"%.2f".format(result.stage2NsfwScore)}) without strong clothed/corroborated signal"
                )
            }
            if (stage2ModeratelySafe &&
                !hasAdultAccountOrLinkBoost &&
                result.pornScore < 0.82f &&
                result.sexyScore < 0.84f &&
                fused.finalCategory != ContentCategory.EXPLICIT.name
            ) {
                return ProactiveShieldVerdict(
                    action = ProactiveShieldAction.HOLD_AND_VERIFY,
                    reason = "Single-model borderline disagreement (porn=${"%.2f".format(result.pornScore)}, s2=${"%.2f".format(result.stage2NsfwScore)}) — holding before cast"
                )
            }
        }

        return ProactiveShieldVerdict(
            action = ProactiveShieldAction.CAST_SHIELD,
            reason = "Proactive safety gate corroborated ${fused.finalCategory}"
        )
    }

    private fun parseHashOrNull(hex: String): Long? {
        if (hex.isBlank()) return null
        return try {
            java.lang.Long.parseUnsignedLong(hex.trim(), 16)
        } catch (_: Exception) {
            null
        }
    }
}
