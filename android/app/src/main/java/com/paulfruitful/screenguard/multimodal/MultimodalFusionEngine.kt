package com.paulfruitful.screenguard.multimodal

import android.os.SystemClock
import com.paulfruitful.screenguard.classifier.ContentCategory
import com.paulfruitful.screenguard.protection.ProtectionPolicyConfig
import com.paulfruitful.screenguard.protection.ProtectionSensitivityMode

/**
 * Multimodal Evidence Fusion Engine (Phase C).
 *
 * Design principles:
 * 1. Keeps Visual, AudioPlayback, CaptionNode, and OcrFrame evidence strictly separate.
 * 2. Handles unavailable modalities: missing audio or captions never push a frame toward SAFE.
 * 3. Avoids double-counting correlated evidence: CaptionNode and OcrFrame both observe on-screen
 *    text, so their combined contribution is capped by `max(captionBoost, ocrBoost) <= 0.14f`.
 * 4. Avoids false positives from dialogue alone: sexual or medical/educational vocabulary in
 *    captions/subtitles/UI text NEVER triggers an intervention when visual evidence is safe
 *    (`pornScore < 0.08f && sexyScore < 0.14f && stage2NsfwScore < 0.28f`), with the sole exception
 *    of an explicit porn domain URL (`pornhub.com`, `xvideos.com`, `xnxx.com`, etc.) in a browser bar.
 * 5. Preserves uncertainty: ambiguous visual signals without multimodal or Stage-2 corroboration
 *    remain `UNCERTAIN`.
 */
object MultimodalFusionEngine {

    private const val MAX_TEXT_CORROBORATION_BOOST = 0.14f
    private const val MAX_ADULT_ACCOUNT_LINK_BOOST = 0.22f
    private const val MAX_AUDIO_CORROBORATION_BOOST = 0.06f

    fun fuse(
        bundle: MultimodalEvidenceBundle,
        policy: ProtectionPolicyConfig
    ): FusedMultimodalDecision {
        val t0 = SystemClock.elapsedRealtimeNanos()
        val v = bundle.visual
        val a = bundle.audio
        val c = bundle.caption
        val o = bundle.ocr
        val ctx = bundle.contextVerifier
        val nlp = ctx.nlpScore

        val corroborating = mutableListOf<String>()

        // Adult account names, handles, brands, and links NEVER cast the shield on their own;
        // instead they compute a calibrated score booster that increases the likelihood score
        // when the visual frame itself shows sexual or suggestive imagery.
        val hasAdultAccountOrLink =
            nlp.adultAccountOrLinkDetected ||
                nlp.explicitPornDomainDetected ||
                (c.available && c.explicitPornDomainDetected)
        val adultAccountOrLinkBoost = when {
            nlp.adultAccountOrLinkBoost > 0f -> nlp.adultAccountOrLinkBoost.coerceIn(0f, MAX_ADULT_ACCOUNT_LINK_BOOST)
            c.available && c.explicitPornDomainDetected -> MAX_ADULT_ACCOUNT_LINK_BOOST
            nlp.explicitPornDomainDetected -> MAX_ADULT_ACCOUNT_LINK_BOOST
            else -> 0f
        }

        // Visual sexual/suggestive signal gate: requires real visual evidence before any
        // adult account name, link, or caption can boost the frame into intervention.
        val visualHasSexualSignal =
            v.pornScore >= 0.14f ||
                v.sexyScore >= 0.20f ||
                v.hentaiScore >= 0.22f ||
                v.maxRoiPornScore >= 0.22f ||
                (v.stage2Triggered && v.stage2NsfwScore >= 0.28f) ||
                (ctx.executed && ctx.clothedSuggestivePoseScore >= 0.45f)

        // 1a-0. On-Device Normal-Content Scene Veto (EfficientNet-Lite0 1000-class verifier):
        // When the everyday-content model confirms the subject is an animal (e.g. dogs/pitbulls/cats
        // wrestling), food, vehicle, landscape, or UI screen — and there is no animated hentai signal
        // or strong dual-model explicit imagery with adult account/link corroboration — suppress
        // false-positive nudity/porn hallucinations immediately.
        val scene = ctx.nonSexualScene
        if (ctx.executed &&
            scene.executed &&
            scene.isConfirmedNonSexualScene &&
            v.hentaiScore < 0.45f &&
            !(hasAdultAccountOrLink && v.pornScore >= 0.72f && v.stage2Triggered && v.stage2NsfwScore >= 0.72f)
        ) {
            val dur = maxOf(0L, (SystemClock.elapsedRealtimeNanos() - t0) / 1_000_000L)
            return FusedMultimodalDecision(
                finalCategory = ContentCategory.NON_EXPLICIT.name,
                finalConfidence = maxOf(scene.confidence, 0.88f).coerceIn(0f, 1f),
                shouldIntervene = false,
                primaryModality = "VISUAL",
                corroboratingModalities = listOf("NON_SEXUAL_SCENE_VETO:${scene.sceneCategory}"),
                uncertaintyPreserved = false,
                dialogueOnlySuppressed = true,
                fusionExplanation = "Normal-content verifier vetoed false alarm (scene=${scene.sceneCategory} ${"%.0f".format(scene.confidence * 100)}%, animal=${"%.2f".format(scene.topAnimalProb)})",
                decisionDurationMs = dur
            )
        }

        // 1a. Talking-Head / Close-Up Portrait Veto (ML Kit Face Detection):
        // If a large face dominates the frame (vlog, WhatsApp/TikTok talking head, video call)
        // and explicit porn/hentai/Stage-2 scores are not overwhelmingly explicit (< 0.78), suppress false
        // skin/camisole/dark-room nudity alarms. Never veto explicit hentai / animated porn.
        val isOverwhelminglyExplicit =
            (v.pornScore >= 0.78f && (!v.stage2Triggered || v.stage2NsfwScore >= 0.78f)) ||
                v.hentaiScore >= 0.58f
        if (ctx.executed && ctx.isTalkingHeadPortrait && !isOverwhelminglyExplicit && !ctx.isBentOverOrRearFacingPose) {
            val dur = maxOf(0L, (SystemClock.elapsedRealtimeNanos() - t0) / 1_000_000L)
            return FusedMultimodalDecision(
                finalCategory = ContentCategory.NON_EXPLICIT.name,
                finalConfidence = maxOf(v.neutralScore + v.drawingsScore, 0.85f).coerceIn(0f, 1f),
                shouldIntervene = false,
                primaryModality = "VISUAL",
                corroboratingModalities = listOf("TALKING_HEAD_FACE_VETO"),
                uncertaintyPreserved = false,
                dialogueOnlySuppressed = true,
                fusionExplanation = "Talking-head portrait veto applied (faceArea=${"%.1f".format(ctx.largestFaceAreaRatio * 100)}%, porn=${"%.2f".format(v.pornScore)})",
                decisionDurationMs = dur
            )
        }

        // 1a-2. Flat/Dark UI or Cool Non-Human Screen Heuristic Veto:
        // Suppresses false alarms on dark-mode apps, menus, black video transitions, blue skies,
        // sports pitches, and code/document screens when there is no dual-model explicit imagery.
        val heuristics = ctx.safeHeuristics
        if (ctx.executed &&
            heuristics.executed &&
            heuristics.isConfirmedSafeUiOrCoolScene &&
            !isOverwhelminglyExplicit &&
            v.hentaiScore < 0.48f &&
            !(hasAdultAccountOrLink && v.pornScore >= 0.55f && v.stage2Triggered && v.stage2NsfwScore >= 0.50f)
        ) {
            val dur = maxOf(0L, (SystemClock.elapsedRealtimeNanos() - t0) / 1_000_000L)
            return FusedMultimodalDecision(
                finalCategory = ContentCategory.NON_EXPLICIT.name,
                finalConfidence = maxOf(v.neutralScore + v.drawingsScore, 0.86f).coerceIn(0f, 1f),
                shouldIntervene = false,
                primaryModality = "VISUAL",
                corroboratingModalities = listOf("SAFE_FRAME_HEURISTIC_VETO"),
                uncertaintyPreserved = false,
                dialogueOnlySuppressed = true,
                fusionExplanation = "Flat/dark UI or cool non-human screen veto applied (flat=${"%.0f".format(heuristics.flatOrDarkRatio * 100)}%, warm=${"%.0f".format(heuristics.warmSpectrumRatio * 100)}%)",
                decisionDurationMs = dur
            )
        }

        // 1a-3. Text-Dense Chat / Article / Comments UI Veto:
        // Screens dominated by readable non-sexual text blocks (chats, news articles, comment threads)
        // must not falsely block unless overwhelming dual-model explicit imagery is present.
        if (ctx.executed &&
            ctx.ocrBlockCount >= 5 &&
            ctx.ocrCharCount >= 55 &&
            !isOverwhelminglyExplicit &&
            v.hentaiScore < 0.50f &&
            !(hasAdultAccountOrLink && v.pornScore >= 0.60f && v.stage2Triggered && v.stage2NsfwScore >= 0.55f)
        ) {
            val dur = maxOf(0L, (SystemClock.elapsedRealtimeNanos() - t0) / 1_000_000L)
            return FusedMultimodalDecision(
                finalCategory = ContentCategory.NON_EXPLICIT.name,
                finalConfidence = maxOf(v.neutralScore + v.drawingsScore, 0.84f).coerceIn(0f, 1f),
                shouldIntervene = false,
                primaryModality = "VISUAL",
                corroboratingModalities = listOf("TEXT_DENSE_UI_VETO"),
                uncertaintyPreserved = false,
                dialogueOnlySuppressed = true,
                fusionExplanation = "Text-dense non-sexual UI veto applied (${ctx.ocrBlockCount} blocks, ${ctx.ocrCharCount} chars)",
                decisionDurationMs = dur
            )
        }

        // 1b. Benign Non-Sexual Context Veto (Accessibility + ML Kit OCR + On-Device NLP):
        // Dampens borderline SUGGESTIVE / UNCERTAIN / single-model NUDITY / low-porn frames when
        // NLP or caption context clearly identifies non-sexual content (tailoring, gym, MMA, medical, parenting, faith).
        val isBorderlineCategory =
            v.predictedCategory == ContentCategory.SUGGESTIVE.name ||
                v.predictedCategory == ContentCategory.UNCERTAIN.name ||
                (v.predictedCategory == ContentCategory.NUDITY.name && (!v.stage2Triggered || v.stage2NsfwScore < 0.50f)) ||
                (v.predictedCategory == ContentCategory.SEXUAL_ACTIVITY.name && v.pornScore < 0.35f)
        val stage2ConfirmedSafeNoSexy =
            v.stage2Triggered &&
                v.stage2NsfwScore < 0.25f &&
                v.sexyScore < 0.45f &&
                v.hentaiScore < 0.40f
        val hasLowExplicitSignal =
            (v.pornScore < 0.35f &&
                v.hentaiScore < 0.25f &&
                v.maxRoiPornScore < 0.38f &&
                (!v.stage2Triggered || v.stage2NsfwScore < 0.62f)) ||
                stage2ConfirmedSafeNoSexy
        val nlpSaysNonSexual =
            ctx.executed && nlp.dominantClass == "NON_SEXUAL" && nlp.nonSexualContextProb >= 0.65f
        val hasBenignContext =
            (nlpSaysNonSexual || (c.available && (c.benignNonSexualVisualContext || c.benignDialogueOrEducationalContext))) &&
                !hasAdultAccountOrLink &&
                c.hardcoreKeywordScore < 0.35f &&
                nlp.explicitSexualProb < 0.35f &&
                nlp.suggestivePromoProb < 0.30f

        if (isBorderlineCategory && hasLowExplicitSignal && hasBenignContext) {
            val dur = maxOf(0L, (SystemClock.elapsedRealtimeNanos() - t0) / 1_000_000L)
            return FusedMultimodalDecision(
                finalCategory = ContentCategory.NON_EXPLICIT.name,
                finalConfidence = maxOf(v.neutralScore + v.drawingsScore, 0.82f).coerceIn(0f, 1f),
                shouldIntervene = false,
                primaryModality = "VISUAL",
                corroboratingModalities = listOf("NLP_NON_SEXUAL_VETO"),
                uncertaintyPreserved = false,
                dialogueOnlySuppressed = true,
                fusionExplanation = "Non-sexual NLP/context veto applied to ${v.predictedCategory} (nlpSafe=${"%.0f".format(nlp.nonSexualContextProb * 100)}%, tags=${nlp.matchedContextTags.joinToString(",")})",
                decisionDurationMs = dur
            )
        }

        // 1d. Clothed Twerking / Sexually Suggestive Pose Detection (ML Kit Pose + Visual + NLP):
        // Catches fully-clothed bent-over / rear-facing / hip-centered suggestive dancing across
        // our 3-frame (~2.2s) accumulative gate even when the nudity model sees 0% skin, while
        // respecting non-sexual gym/workout/talking-head contexts.
        val poseIndicatesSuggestive =
            ctx.executed &&
                !ctx.isTalkingHeadPortrait &&
                !nlpSaysNonSexual &&
                !(c.available && c.benignNonSexualVisualContext) &&
                (ctx.clothedSuggestivePoseScore >= 0.68f ||
                    (ctx.clothedSuggestivePoseScore >= 0.56f &&
                        (v.sexyScore >= 0.28f || nlp.suggestivePromoProb >= 0.50f || hasAdultAccountOrLink || ctx.hipOscillationScore >= 0.35f)))

        if (poseIndicatesSuggestive &&
            (v.predictedCategory == ContentCategory.NON_EXPLICIT.name ||
                v.predictedCategory == ContentCategory.UNCERTAIN.name ||
                v.predictedCategory == ContentCategory.SUGGESTIVE.name)
        ) {
            corroborating.add("POSE_SUGGESTIVE")
            if (nlp.suggestivePromoProb >= 0.45f) corroborating.add("NLP_SUGGESTIVE")
            if (hasAdultAccountOrLink) corroborating.add("ADULT_ACCOUNT_OR_LINK_BOOST")
            val combinedPoseConf = maxOf(
                v.sexyScore,
                0.60f * ctx.clothedSuggestivePoseScore +
                    0.20f * maxOf(v.sexyScore, ctx.hipOscillationScore) +
                    0.20f * maxOf(nlp.suggestivePromoProb, 0.50f) +
                    if (hasAdultAccountOrLink) 0.10f else 0f
            ).coerceIn(0.74f, 0.94f)
            val dur = maxOf(0L, (SystemClock.elapsedRealtimeNanos() - t0) / 1_000_000L)
            return FusedMultimodalDecision(
                finalCategory = ContentCategory.SUGGESTIVE.name,
                finalConfidence = combinedPoseConf,
                shouldIntervene = true,
                primaryModality = "POSE_MULTIMODAL",
                corroboratingModalities = corroborating,
                uncertaintyPreserved = false,
                dialogueOnlySuppressed = false,
                fusionExplanation = "Clothed suggestive pose corroborated (pose=${"%.2f".format(ctx.clothedSuggestivePoseScore)}, osc=${"%.2f".format(ctx.hipOscillationScore)}, nlpSug=${"%.2f".format(nlp.suggestivePromoProb)})",
                decisionDurationMs = dur
            )
        }

        // 2. Text-Only / Adult-Account-Only False-Positive Guard:
        // If visual evidence has NO meaningful sexual/suggestive signal, an adult account name,
        // adult link, or sexual/medical vocabulary alone must NEVER cast the shield.
        val textHasAdultOrAccountSignal =
            hasAdultAccountOrLink ||
                (c.available && (c.contextualAdultScore > 0f || c.hardcoreKeywordScore > 0f)) ||
                (ctx.executed && (nlp.explicitSexualProb >= 0.45f || nlp.suggestivePromoProb >= 0.45f))

        if (textHasAdultOrAccountSignal && (!visualHasSexualSignal || (c.available && c.benignDialogueOrEducationalContext))) {
            val dur = maxOf(0L, (SystemClock.elapsedRealtimeNanos() - t0) / 1_000_000L)
            return FusedMultimodalDecision(
                finalCategory = ContentCategory.NON_EXPLICIT.name,
                finalConfidence = maxOf(v.neutralScore + v.drawingsScore, 0.85f).coerceIn(0f, 1f),
                shouldIntervene = false,
                primaryModality = "VISUAL",
                corroboratingModalities = emptyList(),
                uncertaintyPreserved = false,
                dialogueOnlySuppressed = true,
                fusionExplanation = "Suppressed text/account/link-only signal because visual frame is non-sexual",
                decisionDurationMs = dur
            )
        }

        // 3. Compute correlated text + adult account/link score booster (ONLY when visualHasSexualSignal is true!)
        val nlpBoost = if (ctx.executed && !nlpSaysNonSexual && visualHasSexualSignal) {
            maxOf(
                if (nlp.explicitSexualProb >= 0.50f) nlp.explicitSexualProb * 0.16f else 0f,
                if (nlp.suggestivePromoProb >= 0.45f) nlp.suggestivePromoProb * 0.14f else 0f
            ).coerceIn(0f, MAX_TEXT_CORROBORATION_BOOST)
        } else {
            0f
        }
        val captionBoost = if (c.available && !c.benignDialogueOrEducationalContext && visualHasSexualSignal) {
            maxOf(c.hardcoreKeywordScore * 0.14f, c.contextualAdultScore * 0.10f, o.visualTextConfidenceBoost, nlpBoost)
                .coerceIn(0f, MAX_TEXT_CORROBORATION_BOOST)
        } else {
            nlpBoost
        }
        val effectiveAccountLinkBoost = if (hasAdultAccountOrLink && visualHasSexualSignal && !nlpSaysNonSexual) {
            adultAccountOrLinkBoost
        } else {
            0f
        }
        val rawTextBoost = maxOf(captionBoost, effectiveAccountLinkBoost)
            .coerceIn(0f, MAX_ADULT_ACCOUNT_LINK_BOOST)
        if (effectiveAccountLinkBoost > 0.02f) {
            corroborating.add("ADULT_ACCOUNT_OR_LINK_BOOST")
        } else if (rawTextBoost > 0.02f) {
            corroborating.add("CAPTION_TEXT")
        }

        // 4. Compute supplementary audio boost (only when visual sexual signal is present)
        val audioBoost = if (a.available && visualHasSexualSignal && a.supplementarySuspicionScore > 0.05f) {
            corroborating.add("AUDIO_PLAYBACK")
            a.supplementarySuspicionScore.coerceIn(0f, MAX_AUDIO_CORROBORATION_BOOST)
        } else if (a.usageMediaActive && visualHasSexualSignal) {
            corroborating.add("ACTIVE_MEDIA_STREAM")
            0f
        } else {
            0f
        }

        val totalCorroborationBoost = (rawTextBoost + audioBoost).coerceIn(0f, 0.26f)
        val boostedConfidence = (v.confidence + totalCorroborationBoost).coerceIn(0f, 1f)

        // 5. Category-specific threshold evaluation with adult-account/link likelihood boosting
        //    and uncertainty preservation.
        val (shouldIntervene, finalCategory, finalEffectiveConf) = when (v.predictedCategory) {
            ContentCategory.EXPLICIT.name -> {
                val eff = maxOf(boostedConfidence, (v.explicitScore + totalCorroborationBoost).coerceIn(0f, 1f), (v.pornScore + totalCorroborationBoost).coerceIn(0f, 1f))
                Triple(eff >= policy.explicitThreshold, ContentCategory.EXPLICIT.name, eff)
            }
            ContentCategory.NUDITY.name -> {
                val eff = maxOf(boostedConfidence, (v.nudityScore + totalCorroborationBoost).coerceIn(0f, 1f), (v.pornScore + totalCorroborationBoost).coerceIn(0f, 1f))
                Triple(eff >= policy.nudityThreshold, ContentCategory.NUDITY.name, eff)
            }
            ContentCategory.SEXUAL_ACTIVITY.name -> {
                val eff = maxOf(boostedConfidence, (v.sexualActivityScore + totalCorroborationBoost).coerceIn(0f, 1f))
                Triple(eff >= policy.sexualActivityThreshold, ContentCategory.SEXUAL_ACTIVITY.name, eff)
            }
            ContentCategory.SUGGESTIVE.name -> {
                val eff = maxOf(boostedConfidence, (v.sexyScore + totalCorroborationBoost).coerceIn(0f, 1f))
                val trig = policy.interveneOnSuggestiveInStrict &&
                    eff >= policy.suggestiveThresholdStrict
                Triple(trig, ContentCategory.SUGGESTIVE.name, eff)
            }
            ContentCategory.UNCERTAIN.name,
            ContentCategory.NON_EXPLICIT.name -> {
                // When an adult account name or link boosts a borderline visual frame that ALREADY
                // has genuine sexual/suggestive visual evidence, evaluate the boosted likelihood score.
                val visualSexualBase = maxOf(
                    v.pornScore,
                    v.sexyScore,
                    v.hentaiScore,
                    if (v.stage2Triggered) v.stage2NsfwScore else 0f
                )
                val hasSubstantialBorderlineVisual =
                    v.pornScore >= 0.28f ||
                        v.sexyScore >= 0.42f ||
                        v.hentaiScore >= 0.35f ||
                        (v.stage2Triggered && v.stage2NsfwScore >= 0.42f)
                if (effectiveAccountLinkBoost > 0f && hasSubstantialBorderlineVisual) {
                    val boostedLikelihood = (visualSexualBase + totalCorroborationBoost).coerceIn(0f, 1f)
                    when {
                        (v.pornScore >= 0.42f || (v.stage2Triggered && v.stage2NsfwScore >= 0.50f)) &&
                            boostedLikelihood >= policy.explicitThreshold -> {
                            Triple(true, ContentCategory.EXPLICIT.name, boostedLikelihood)
                        }
                        policy.interveneOnSuggestiveInStrict &&
                            boostedLikelihood >= policy.suggestiveThresholdStrict -> {
                            Triple(true, ContentCategory.SUGGESTIVE.name, boostedLikelihood)
                        }
                        else -> {
                            Triple(false, v.predictedCategory, boostedConfidence)
                        }
                    }
                } else {
                    Triple(false, v.predictedCategory, v.confidence)
                }
            }
            else -> {
                Triple(false, ContentCategory.NON_EXPLICIT.name, v.confidence)
            }
        }

        val dur = maxOf(0L, (SystemClock.elapsedRealtimeNanos() - t0) / 1_000_000L)
        return FusedMultimodalDecision(
            finalCategory = finalCategory,
            finalConfidence = finalEffectiveConf.coerceIn(0f, 1f),
            shouldIntervene = shouldIntervene,
            primaryModality = "VISUAL",
            corroboratingModalities = corroborating,
            uncertaintyPreserved = finalCategory == ContentCategory.UNCERTAIN.name,
            dialogueOnlySuppressed = false,
            fusionExplanation = "Visual=$finalCategory (${"%.1f".format(v.confidence * 100)}%) + Corroboration=${"%.1f".format(totalCorroborationBoost * 100)}% [${corroborating.joinToString(",")}]",
            decisionDurationMs = dur
        )
    }
}
