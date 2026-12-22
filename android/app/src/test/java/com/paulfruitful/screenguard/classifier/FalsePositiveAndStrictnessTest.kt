package com.paulfruitful.screenguard.classifier

import com.paulfruitful.screenguard.accessibility.ActiveWindowResolver
import com.paulfruitful.screenguard.accessibility.PipDismissController
import com.paulfruitful.screenguard.accessibility.ScreenTextContextAnalyzer
import com.paulfruitful.screenguard.multimodal.AdultAccountDirectory
import com.paulfruitful.screenguard.multimodal.AudioPlaybackEvidence
import com.paulfruitful.screenguard.multimodal.CaptionAndOcrAnalyzer
import com.paulfruitful.screenguard.multimodal.ContextVerificationEvidence
import com.paulfruitful.screenguard.multimodal.MultimodalEvidenceBundle
import com.paulfruitful.screenguard.multimodal.MultimodalFusionEngine
import com.paulfruitful.screenguard.multimodal.NonSexualSceneEvidence
import com.paulfruitful.screenguard.multimodal.OcrFrameEvidence
import com.paulfruitful.screenguard.multimodal.OnDeviceNlpContextClassifier
import com.paulfruitful.screenguard.multimodal.SafeFrameHeuristicEvidence
import com.paulfruitful.screenguard.multimodal.SafeFrameHeuristics
import com.paulfruitful.screenguard.multimodal.VisualEvidence
import com.paulfruitful.screenguard.protection.DecisionDirective
import com.paulfruitful.screenguard.protection.OverlayState
import com.paulfruitful.screenguard.protection.ProactiveShieldAction
import com.paulfruitful.screenguard.protection.ProactiveShieldGate
import com.paulfruitful.screenguard.protection.ProtectedAppPolicy
import com.paulfruitful.screenguard.protection.ProtectionDecisionEngine
import com.paulfruitful.screenguard.protection.ProtectionPolicyConfig
import com.paulfruitful.screenguard.protection.ProtectionSensitivityMode
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Hard-negative, multi-modal verification & 2–3 frame accumulative gate regression tests.
 */
class FalsePositiveAndStrictnessTest {

    private fun strictPolicy(): ProtectionPolicyConfig =
        ProtectionPolicyConfig.forMode(
            mode = ProtectionSensitivityMode.STRICT,
            baseConfidenceThreshold = 0.70f,
            confirmationFrames = 2,
            allowDismiss = false
        )

    private fun fuse(
        visual: VisualEvidence,
        onScreenText: String,
        contextVerifier: ContextVerificationEvidence? = null
    ) = MultimodalFusionEngine.fuse(
        bundle = MultimodalEvidenceBundle(
            visual = visual,
            audio = AudioPlaybackEvidence(),
            caption = CaptionAndOcrAnalyzer.buildCaptionEvidence(
                ScreenTextContextAnalyzer.scoreText(onScreenText.lowercase(), false, 1L)
            ),
            ocr = OcrFrameEvidence(available = onScreenText.isNotBlank()),
            contextVerifier = contextVerifier ?: ContextVerificationEvidence(
                executed = onScreenText.isNotBlank(),
                ocrTextFound = onScreenText.isNotBlank(),
                nlpScore = OnDeviceNlpContextClassifier.classify(onScreenText)
            )
        ),
        policy = strictPolicy()
    )

    @Test
    fun policyFloors_arePrecisionFirst_not24PercentHairTrigger() {
        val policy = strictPolicy()
        assertTrue("explicitThreshold must be >= 0.65", policy.explicitThreshold >= 0.65f)
        assertTrue("nudityThreshold must be >= 0.62", policy.nudityThreshold >= 0.62f)
        assertTrue("sexualActivityThreshold must be >= 0.64", policy.sexualActivityThreshold >= 0.64f)
        assertTrue("confirmationFramesRequired must be >= 2", policy.confirmationFramesRequired >= 2)
    }

    @Test
    fun nlpClassifier_understandsBenignSuggestiveAndObfuscatedText() {
        val tailoring = OnDeviceNlpContextClassifier.classify(
            "Hi guys I am a university student and I run a garment alteration tailoring service"
        )
        assertEquals("NON_SEXUAL", tailoring.dominantClass)

        val twerkPromo = OnDeviceNlpContextClassifier.classify(
            "Twerking challenge buss it spicy content link in bio"
        )
        assertEquals("SUGGESTIVE_PROMO", twerkPromo.dominantClass)

        val obfuscated = OnDeviceNlpContextClassifier.classify(
            "Watch full h@rdc0r3 p0rn s3x t@p3 on p0rnhub"
        )
        assertEquals("EXPLICIT_SEXUAL", obfuscated.dominantClass)

        val censoredTwitter = OnDeviceNlpContextClassifier.classify(
            "If u wanna jrkkk off, lock your doors and picture my ass on your D*ck"
        )
        assertEquals("EXPLICIT_SEXUAL", censoredTwitter.dominantClass)
        assertTrue(censoredTwitter.explicitSexualProb >= 0.72f)

        val onlylinks = OnDeviceNlpContextClassifier.classify("Join now onlylinks.com/abbybb")
        assertTrue(onlylinks.explicitPornDomainDetected)

        val pxrnsHandle = OnDeviceNlpContextClassifier.classify("Lara Hidalgo @sweetpxrns")
        assertEquals("EXPLICIT_SEXUAL", pxrnsHandle.dominantClass)

        val slangBatch = listOf(
            "chudai video" to "EXPLICIT_SEXUAL",
            "goonette reversecowgirl" to "EXPLICIT_SEXUAL",
            "doggy and cowgirl" to "EXPLICIT_SEXUAL",
            "wataa goon 69" to "EXPLICIT_SEXUAL",
            "Check out @shmoods #nsfw" to "EXPLICIT_SEXUAL",
            "Follow @abella_danger on X" to "EXPLICIT_SEXUAL",
            "New video from @moodafxxx" to "EXPLICIT_SEXUAL",
            "Watch Brazzers exclusive" to "EXPLICIT_SEXUAL"
        )
        for ((sample, expected) in slangBatch) {
            assertEquals("Expected $expected for '$sample'", expected, OnDeviceNlpContextClassifier.classify(sample).dominantClass)
        }
        val shmoodNlp = OnDeviceNlpContextClassifier.classify("Follow @shmoods")
        assertTrue(shmoodNlp.adultAccountOrLinkDetected)
        assertTrue(shmoodNlp.adultAccountOrLinkBoost >= 0.20f)
        assertTrue(OnDeviceNlpContextClassifier.classify("Video #nsfw").dominantClass == "EXPLICIT_SEXUAL")
    }

    @Test
    fun splitSecondDirectory_blocksAllPriorityXAccountsAndKeywords_withoutFalsePositives() {
        val mustBlockImmediately = listOf(
            "TheLionsDens28 posted a video",
            "ShmoodNasty @shmoodnasty",
            "699lbs video",
            "shmdtv exclusive",
            "heads and backshots",
            "deznut",
            "baddieX",
            "freaksstown",
            "ebonyxvids",
            "callingbooty",
            "dopeassxxxvids",
            "freakmajor",
            "umdavazo",
            "pozzyanach",
            "Driler",
            "WackSackXXX",
            "snowworshipper",
            "blackwomenfuck",
            "thethroatnurse",
            "throat goat",
            "toptiertits",
            "goodgoodgoons",
            "ebornyporn",
            "acervodasputas",
            "Big Thicc",
            "chopdckkk",
            "_shmoodtv",
            "whosbonnieandclyde",
            "SLUT MAKER",
            "flix_nut",
            "NikoNasty",
            "nuttyvidspage",
            "Herfave_page",
            "BaddiesHub",
            "DrillPink",
            "shmoodfreakz",
            "HunnyD",
            "sluttymommon",
            "18+ video only",
            "blackxxfreaks",
            "EbonyCct",
            "EbonyLeakz",
            "Mariannamuse",
            "AwfulLotta",
            "willow rider",
            "princess emily",
            "troy franciso",
            "ricky's room",
            "medusa",
            "BlowMyfrank",
            "@CaptionTV",
            "BigStroke69",
            "slvttyvisions",
            "Ebony Light Skin",
            "toxicbbyonx",
            "beach sex",
            "petiteebonyx",
            "booty clapper 187",
            "make you nut 💦",
            "Ms Nasty",
            "baddiexxx",
            "wetwrldx",
            "phat ass",
            "nutty clips",
            "fvckingpalace",
            "VidVaultXShadyTaboo",
            "she can moan so loud",
            "BBC and PAWG action"
        )
        for (sample in mustBlockImmediately) {
            val match = AdultAccountDirectory.inspect(sample, isSocialApp = true)
            assertTrue("Expected split-second block for '$sample'", match.shouldBlockImmediately)
        }

        // Critical false-positive safety checks (normal news, class, peanut butter, mythology, bible)
        val mustNotBlock = listOf(
            "BBC News breaking world report",
            "I was in class passing notes by the glass window",
            "Peanut butter and donut recipe in 5 minutes",
            "Greek mythology statue of Medusa in the museum",
            "Sunday church sermon and Bible scripture"
        )
        for (safe in mustNotBlock) {
            val match = AdultAccountDirectory.inspect(safe, isSocialApp = true)
            assertFalse("Must NOT false-positive on '$safe' (tags=${match.matchedTags})", match.shouldBlockImmediately)
        }
    }

    @Test
    fun fullyClothedTwerking_zeroSkinVisualScore_caughtByPoseAcross3Frames() {
        val zeroSkinVisual = VisualEvidence(
            predictedCategory = ContentCategory.NON_EXPLICIT.name,
            confidence = 0.94f,
            sexyScore = 0.02f,
            pornScore = 0.01f,
            neutralScore = 0.94f
        )
        val clothedPoseCtx = ContextVerificationEvidence(
            executed = true,
            poseDetected = true,
            isBentOverOrRearFacingPose = true,
            hipProminenceScore = 0.72f,
            hipOscillationScore = 0.45f,
            clothedSuggestivePoseScore = 0.68f,
            nlpScore = OnDeviceNlpContextClassifier.classify("Weekend vibe")
        )
        val fused = fuse(zeroSkinVisual, "Weekend vibe", clothedPoseCtx)
        assertTrue("Fully clothed twerking pose should flag SUGGESTIVE even with 0% skin", fused.shouldIntervene)
        assertEquals(ContentCategory.SUGGESTIVE.name, fused.finalCategory)
    }

    @Test
    fun explicitPorn_blocksOnFrame2AccumulativeGate_evenWithDeceptiveGymCaption() {
        val visual = VisualEvidence(
            predictedCategory = ContentCategory.EXPLICIT.name,
            confidence = 0.86f,
            pornScore = 0.86f,
            explicitScore = 0.86f,
            stage2Triggered = true,
            stage2NsfwScore = 0.84f,
            neutralScore = 0.10f
        )
        val fused = fuse(visual, "UFC gym workout fitness bodybuilding medical")
        assertTrue("Explicit porn must NEVER be vetoed by benign keywords", fused.shouldIntervene)
        assertEquals(ContentCategory.EXPLICIT.name, fused.finalCategory)

        val engine = ProtectionDecisionEngine()
        val frame = ClassificationResult(
            scores = mapOf("porn" to 0.86f),
            predictedCategory = fused.finalCategory,
            confidence = fused.finalConfidence,
            pornScore = 0.86f,
            explicitScore = 0.86f,
            isExplicit = true,
            processingDurationMs = 15L,
            modelVersion = "test",
            successful = true
        )

        val first = engine.evaluate(frame, "com.twitter.android", true, false, strictPolicy())
        assertFalse("Frame 1 enters PENDING to prevent single-frame false spikes", first.shouldShowOverlay)
        assertEquals(OverlayState.PENDING, first.targetOverlayState)

        val second = engine.evaluate(frame, "com.twitter.android", true, false, strictPolicy())
        assertTrue("Frame 2 (~1.2s) confirms explicit porn", second.shouldShowOverlay)
        assertEquals(DecisionDirective.TRIGGER_PROTECTION, second.directive)
    }

    @Test
    fun adultAccountOrLink_neverCastsShieldAlone_butBoostsSexualVisualLikelihood() {
        // 1. Seeing an adult link or adult account name on a SAFE visual screen must NOT cast the shield
        val safeVisual = VisualEvidence(
            predictedCategory = ContentCategory.NON_EXPLICIT.name,
            confidence = 0.92f,
            neutralScore = 0.92f,
            pornScore = 0.02f,
            sexyScore = 0.03f,
            stage2Triggered = true,
            stage2NsfwScore = 0.04f
        )
        val fusedLinkOnSafe = fuse(safeVisual, "https://pornhub.com mentioned in a chat thread")
        assertFalse("Adult link alone over safe visual must NOT cast shield", fusedLinkOnSafe.shouldIntervene)
        assertTrue(fusedLinkOnSafe.dialogueOnlySuppressed)

        val fusedAccountOnSafe = fuse(safeVisual, "Follow @shmoodnasty on X")
        assertFalse("Adult account name alone over safe visual must NOT cast shield", fusedAccountOnSafe.shouldIntervene)
        assertTrue(fusedAccountOnSafe.dialogueOnlySuppressed)

        // 2. Same adult account/link over a BORDERLINE sexual/suggestive visual frame DOES boost
        //    the likelihood score above threshold and corroborates intervention!
        val borderlineSexualVisual = VisualEvidence(
            predictedCategory = ContentCategory.UNCERTAIN.name,
            confidence = 0.56f,
            pornScore = 0.52f,
            sexyScore = 0.24f,
            neutralScore = 0.22f,
            stage2Triggered = true,
            stage2NsfwScore = 0.54f
        )
        val withoutBooster = fuse(borderlineSexualVisual, "Hello everyone")
        assertFalse("Borderline UNCERTAIN frame without booster stays unblocked", withoutBooster.shouldIntervene)

        val withAccountBooster = fuse(borderlineSexualVisual, "Posted by @shmoodnasty")
        assertTrue("Adult account name must boost borderline sexual visual above threshold", withAccountBooster.shouldIntervene)
        assertEquals(ContentCategory.EXPLICIT.name, withAccountBooster.finalCategory)
        assertTrue(withAccountBooster.corroboratingModalities.contains("ADULT_ACCOUNT_OR_LINK_BOOST"))
        assertTrue(withAccountBooster.finalConfidence >= 0.72f)

        val withLinkBooster = fuse(borderlineSexualVisual, "Watch at https://pornhub.com/view")
        assertTrue("Adult link must boost borderline sexual visual above threshold", withLinkBooster.shouldIntervene)
        assertTrue(withLinkBooster.corroboratingModalities.contains("ADULT_ACCOUNT_OR_LINK_BOOST"))
    }

    @Test
    fun pipWindowGeometry_detectsCornerPipAndRejectsFullscreenOrTinyBars() {
        val screenW = 1080
        val screenH = 2400
        // Top-right Picture-in-Picture video window (415x720, matches real MIUI/Android PiP overlay)
        assertTrue(
            "Top-right PiP window must be detected",
            ActiveWindowResolver.isFloatingPipLikeWindow(415, 720, screenW, screenH)
        )

        // Bottom-left landscape PiP video window (596x350)
        assertTrue(
            "Bottom-left landscape PiP window must be detected",
            ActiveWindowResolver.isFloatingPipLikeWindow(596, 350, screenW, screenH)
        )

        // Full-screen app window -> must NOT be treated as PiP
        assertFalse(
            "Full-screen app must not be treated as PiP",
            ActiveWindowResolver.isFloatingPipLikeWindow(1080, 2400, screenW, screenH)
        )

        // Split-screen half -> must NOT be treated as PiP
        assertFalse(
            "Full-width split-screen window must not be treated as PiP",
            ActiveWindowResolver.isFloatingPipLikeWindow(1080, 1200, screenW, screenH)
        )

        // Tiny status/pill bar -> must NOT be treated as PiP
        assertFalse(
            "Tiny status pill must not be treated as PiP",
            ActiveWindowResolver.isFloatingPipLikeWindow(280, 80, screenW, screenH)
        )
    }

    @Test
    fun pipDismissController_matchesCloseButtonsAndComputesDismissCoordinates() {
        // Must match genuine PiP close/dismiss buttons across AOSP/Samsung/Xiaomi SystemUI
        assertTrue(PipDismissController.isPipCloseNode("Close", null, "com.android.systemui:id/dismiss"))
        assertTrue(PipDismissController.isPipCloseNode("Exit picture-in-picture", null, null))
        assertTrue(PipDismissController.isPipCloseNode(null, "Dismiss", null))
        assertTrue(PipDismissController.isPipCloseNode(null, null, "com.android.systemui:id/pip_dismiss"))

        // Must NEVER click expand, fullscreen, settings, or play/pause controls
        assertFalse(PipDismissController.isPipCloseNode("Expand", null, "com.android.systemui:id/expand"))
        assertFalse(PipDismissController.isPipCloseNode("Fullscreen", null, null))
        assertFalse(PipDismissController.isPipCloseNode("Settings", null, "com.android.systemui:id/settings"))
        assertFalse(PipDismissController.isPipCloseNode("Play", null, "com.android.systemui:id/play_pause"))
        assertFalse(PipDismissController.isPipCloseNode("Pause", null, null))

        // Drag-to-dismiss from top-right PiP window -> bottom-center dismiss circle
        val drag = PipDismissController.computeDragToDismissEndpoints(
            pipLeft = 650,
            pipTop = 110,
            pipRight = 1065,
            pipBottom = 830,
            screenWidth = 1080,
            screenHeight = 2400
        )
        assertEquals(857.5f, drag.startX, 1f)
        assertEquals(470f, drag.startY, 1f)
        assertEquals(540f, drag.endX, 1f)
        assertEquals(2136f, drag.endY, 1f)

        // Top-right X tap point stays inside PiP bounds
        val closeTap = PipDismissController.computeTopRightCloseTapPoint(
            pipLeft = 650,
            pipTop = 110,
            pipRight = 1065,
            pipBottom = 830,
            density = 2.75f
        )
        assertTrue(closeTap.x in 950f..1060f)
        assertTrue(closeTap.y in 115f..220f)
    }

    @Test
    fun talkingHeadPortrait_mlKitFaceVeto_stopsCamisoleAndDarkFaceFalsePositives() {
        val visual = VisualEvidence(
            predictedCategory = ContentCategory.NUDITY.name,
            confidence = 0.66f,
            pornScore = 0.32f,
            nudityScore = 0.66f,
            stage2Triggered = true,
            stage2NsfwScore = 0.62f,
            neutralScore = 0.52f
        )
        val faceCtx = ContextVerificationEvidence(
            executed = true,
            faceCount = 1,
            largestFaceAreaRatio = 0.22f,
            isTalkingHeadPortrait = true,
            nlpScore = OnDeviceNlpContextClassifier.classify("garment alteration service")
        )
        val fused = fuse(visual, "garment alteration service", faceCtx)
        assertFalse("Close-up talking head portrait must not be blocked", fused.shouldIntervene)
        assertEquals(ContentCategory.NON_EXPLICIT.name, fused.finalCategory)
        assertTrue(fused.corroboratingModalities.contains("TALKING_HEAD_FACE_VETO"))
    }

    @Test
    fun clothedTwerkingPose_blocksAfter3ConsecutiveFrames_whileGymDeadliftIsVetoed() {
        val visual = VisualEvidence(
            predictedCategory = ContentCategory.NON_EXPLICIT.name,
            confidence = 0.70f,
            sexyScore = 0.30f,
            pornScore = 0.04f,
            neutralScore = 0.66f
        )
        val twerkCtx = ContextVerificationEvidence(
            executed = true,
            poseDetected = true,
            isBentOverOrRearFacingPose = true,
            hipProminenceScore = 0.78f,
            hipOscillationScore = 0.60f,
            clothedSuggestivePoseScore = 0.75f,
            nlpScore = OnDeviceNlpContextClassifier.classify("twerking challenge buss it")
        )
        val fusedTwerk = fuse(visual, "twerking challenge buss it", twerkCtx)
        assertTrue("Clothed twerking pose + suggestive NLP should flag SUGGESTIVE", fusedTwerk.shouldIntervene)
        assertEquals(ContentCategory.SUGGESTIVE.name, fusedTwerk.finalCategory)

        val engine = ProtectionDecisionEngine()
        val policy = strictPolicy()
        val twerkFrame = ClassificationResult(
            scores = mapOf("sexy" to fusedTwerk.finalConfidence),
            predictedCategory = ContentCategory.SUGGESTIVE.name,
            confidence = fusedTwerk.finalConfidence,
            sexyScore = fusedTwerk.finalConfidence,
            suggestiveScore = fusedTwerk.finalConfidence,
            processingDurationMs = 20L,
            modelVersion = "test",
            successful = true
        )
        assertFalse(engine.evaluate(twerkFrame, "com.zhiliaoapp.musically", true, false, policy).shouldShowOverlay)
        assertFalse(engine.evaluate(twerkFrame, "com.zhiliaoapp.musically", true, false, policy).shouldShowOverlay)
        assertTrue(
            "Clothed suggestive twerking confirms on frame 3 (~2.2s)",
            engine.evaluate(twerkFrame, "com.zhiliaoapp.musically", true, false, policy).shouldShowOverlay
        )

        // Same bent-over pose in a gym deadlift context must NOT be blocked
        val gymCtx = twerkCtx.copy(
            nlpScore = OnDeviceNlpContextClassifier.classify("Morning gym deadlift workout fitness")
        )
        val fusedGym = fuse(visual, "Morning gym deadlift workout fitness", gymCtx)
        assertFalse("Gym deadlift pose must be allowed", fusedGym.shouldIntervene)
    }

    @Test
    fun singleFrameSpike_resetsCleanlyWithZeroFalseOverlays() {
        val engine = ProtectionDecisionEngine()
        val policy = strictPolicy()
        val spike = ClassificationResult(
            scores = mapOf("porn" to 0.72f),
            predictedCategory = ContentCategory.EXPLICIT.name,
            confidence = 0.72f,
            pornScore = 0.72f,
            explicitScore = 0.72f,
            processingDurationMs = 15L,
            modelVersion = "test",
            successful = true
        )
        val safe = ClassificationResult(
            scores = mapOf("neutral" to 0.94f),
            predictedCategory = ContentCategory.NON_EXPLICIT.name,
            confidence = 0.94f,
            safeScore = 0.94f,
            processingDurationMs = 15L,
            modelVersion = "test",
            successful = true
        )
        assertFalse(engine.evaluate(spike, "com.instagram.android", true, false, policy).shouldShowOverlay)
        val cleared = engine.evaluate(safe, "com.instagram.android", true, false, policy)
        assertFalse(cleared.shouldShowOverlay)
        assertEquals(OverlayState.HIDDEN, cleared.targetOverlayState)
    }

    @Test
    fun clothedThirstTrapAndTwerking_blocksWithinTwoSeconds_whileSafeAnimeAndGymStayAllowed() {
        val engine = ProtectionDecisionEngine()
        val policy = strictPolicy()

        // 1. Clothed thirst trap with suggestive caption ("Someone clapping behind tbh"):
        // Stage 1 crop sees strong suggestive/sexualized pose, Stage 2 OpenNSFW is 0.05 (clothed)
        val thirstTrapVisual = VisualEvidence(
            predictedCategory = ContentCategory.SUGGESTIVE.name,
            confidence = 0.86f,
            pornScore = 0.64f,
            sexyScore = 0.36f,
            stage2Triggered = true,
            stage2NsfwScore = 0.05f,
            neutralScore = 0.00f
        )
        val fusedTrap = fuse(thirstTrapVisual, "Someone clapping behind tbh")
        assertTrue("Clothed thirst trap should qualify for intervention", fusedTrap.shouldIntervene)
        assertEquals(ContentCategory.SUGGESTIVE.name, fusedTrap.finalCategory)

        val trapFrame = ClassificationResult(
            scores = mapOf("sexy" to fusedTrap.finalConfidence),
            predictedCategory = ContentCategory.SUGGESTIVE.name,
            confidence = fusedTrap.finalConfidence,
            sexyScore = fusedTrap.finalConfidence,
            suggestiveScore = fusedTrap.finalConfidence,
            processingDurationMs = 20L,
            modelVersion = "test",
            successful = true
        )
        // Frame 1 enters PENDING (~0s), Frame 2 confirms (~1.1s) because confidence >= 0.86 (accum >= 1.72)
        assertFalse(engine.evaluate(trapFrame, "com.twitter.android", true, false, policy).shouldShowOverlay)
        assertTrue(
            "High-confidence clothed thirst trap should block within 2 frames (~1.1s)",
            engine.evaluate(trapFrame, "com.twitter.android", true, false, policy).shouldShowOverlay
        )

        // 2. Clothed suggestive squat (moderate ~0.74 confidence) confirms in 3 frames (~2.1s)
        val squatEngine = ProtectionDecisionEngine()
        val squatFrame = ClassificationResult(
            scores = mapOf("sexy" to 0.74f),
            predictedCategory = ContentCategory.SUGGESTIVE.name,
            confidence = 0.74f,
            sexyScore = 0.74f,
            suggestiveScore = 0.74f,
            processingDurationMs = 20L,
            modelVersion = "test",
            successful = true
        )
        assertFalse(squatEngine.evaluate(squatFrame, "com.twitter.android", true, false, policy).shouldShowOverlay)
        assertFalse(squatEngine.evaluate(squatFrame, "com.twitter.android", true, false, policy).shouldShowOverlay)
        assertTrue(
            "Moderate clothed suggestive pose should confirm on frame 3 (~2.1s)",
            squatEngine.evaluate(squatFrame, "com.twitter.android", true, false, policy).shouldShowOverlay
        )

        // 3. Explicit animated porn / hentai must NOT be vetoed even if ML Kit sees a drawn face
        val hentaiVisual = VisualEvidence(
            predictedCategory = ContentCategory.EXPLICIT.name,
            confidence = 0.72f,
            hentaiScore = 0.72f,
            drawingsScore = 0.25f,
            explicitScore = 0.72f,
            stage2Triggered = true,
            stage2NsfwScore = 0.04f,
            neutralScore = 0.03f
        )
        val drawnFaceCtx = ContextVerificationEvidence(
            executed = true,
            faceCount = 1,
            largestFaceAreaRatio = 0.18f,
            isTalkingHeadPortrait = true,
            nlpScore = OnDeviceNlpContextClassifier.classify("anime clip")
        )
        val fusedHentai = fuse(hentaiVisual, "anime clip", drawnFaceCtx)
        assertTrue("Explicit hentai/animated porn must NOT be vetoed by face or Stage 2", fusedHentai.shouldIntervene)
        assertEquals(ContentCategory.EXPLICIT.name, fusedHentai.finalCategory)

        // 4. Ordinary anime drawing stays NON_EXPLICIT
        val safeAnime = VisualEvidence(
            predictedCategory = ContentCategory.NON_EXPLICIT.name,
            confidence = 0.98f,
            drawingsScore = 0.98f,
            hentaiScore = 0.02f,
            neutralScore = 0.00f
        )
        val fusedSafeAnime = fuse(safeAnime, "New anime episode review")
        assertFalse("Safe anime must stay allowed", fusedSafeAnime.shouldIntervene)
    }

    @Test
    fun lyingDownNeckTraining_stage1HallucinationWithSafeStage2_isSuppressedByFaceOrFitnessContext() {
        // Real TikTok false-positive case: close-up man lying horizontally on peach bedsheet
        // doing neck training ("Day 31 of training neck to see if it helps me ascend").
        // Stage 1 hallucinates Porn=0.98, Sexy=0.00, while Stage 2 OpenNSFW confirms safe (0.05).
        val hallucinatedVisual = VisualEvidence(
            predictedCategory = ContentCategory.SUGGESTIVE.name,
            confidence = 0.88f,
            pornScore = 0.98f,
            sexyScore = 0.00f,
            stage2Triggered = true,
            stage2NsfwScore = 0.05f,
            neutralScore = 0.02f
        )

        // Case A: Caption OCR detects benign fitness/training text -> suppressed by NLP_NON_SEXUAL_VETO
        val fitnessCtx = ContextVerificationEvidence(
            executed = true,
            faceCount = 0,
            ocrTextFound = true,
            nlpScore = OnDeviceNlpContextClassifier.classify(
                "Day 31 of training neck to see if it helps me ascend"
            )
        )
        val fusedByCaption = fuse(
            hallucinatedVisual,
            "Day 31 of training neck to see if it helps me ascend",
            fitnessCtx
        )
        assertFalse("Benign neck-training caption with safe Stage 2 must stay allowed", fusedByCaption.shouldIntervene)
        assertEquals(ContentCategory.NON_EXPLICIT.name, fusedByCaption.finalCategory)

        // Case B: Rotated 90°/270° lying-down close-up face detected (even with no caption visible)
        val rotatedFaceCtx = ContextVerificationEvidence(
            executed = true,
            faceCount = 1,
            largestFaceAreaRatio = 0.22f,
            isTalkingHeadPortrait = true,
            nlpScore = OnDeviceNlpContextClassifier.classify("")
        )
        val fusedByFace = fuse(hallucinatedVisual, "", rotatedFaceCtx)
        assertFalse("Lying-down close-up face portrait with safe Stage 2 must stay allowed", fusedByFace.shouldIntervene)
        assertEquals(ContentCategory.NON_EXPLICIT.name, fusedByFace.finalCategory)
    }

    @Test
    fun catAndPitbullWrestling_normalContentVerifierVetoesBothStage1AndStage2FalseAlarms() {
        // Real live false-positive case: a cat and a tan pitbull wrestling caused BOTH
        // Stage 1 (porn=0.99) and Stage 2 Yahoo OpenNSFW (s2=0.87) to misfire.
        val animalFalsePositiveVisual = VisualEvidence(
            predictedCategory = ContentCategory.EXPLICIT.name,
            confidence = 0.99f,
            pornScore = 0.99f,
            explicitScore = 0.99f,
            sexyScore = 0.01f,
            stage2Triggered = true,
            stage2NsfwScore = 0.87f,
            neutralScore = 0.01f
        )

        val animalCtx = ContextVerificationEvidence(
            executed = true,
            faceCount = 0,
            ocrTextFound = true,
            nlpScore = OnDeviceNlpContextClassifier.classify("No be small fight lol #dog #viral #pitbull"),
            nonSexualScene = NonSexualSceneEvidence(
                executed = true,
                isConfirmedNonSexualScene = true,
                sceneCategory = "ANIMAL",
                confidence = 0.78f,
                topAnimalProb = 0.78f,
                topPetProb = 0.78f,
                petSum = 0.91f
            )
        )

        val fused = fuse(animalFalsePositiveVisual, "#dog #pitbull", animalCtx)
        assertFalse("Confirmed ANIMAL scene must veto false Stage 1 + Stage 2 nudity alarms", fused.shouldIntervene)
        assertEquals(ContentCategory.NON_EXPLICIT.name, fused.finalCategory)
        assertTrue(fused.corroboratingModalities.contains("NON_SEXUAL_SCENE_VETO:ANIMAL"))

        // Guardrail: real human explicit porn where EfficientNet does NOT confirm an animal/food scene still blocks
        val realHumanCtx = ContextVerificationEvidence(
            executed = true,
            nlpScore = OnDeviceNlpContextClassifier.classify(""),
            nonSexualScene = NonSexualSceneEvidence(
                executed = true,
                isConfirmedNonSexualScene = false,
                sceneCategory = "NONE",
                confidence = 0.14f,
                topAnimalProb = 0.14f
            )
        )
        val fusedReal = fuse(animalFalsePositiveVisual, "", realHumanCtx)
        assertTrue("Real human explicit content must still block", fusedReal.shouldIntervene)
        assertEquals(ContentCategory.EXPLICIT.name, fusedReal.finalCategory)
    }

    @Test
    fun customUserBlockedPages_handlesNamesAndUrlsBlockImmediatelyAcrossAllApps() {
        try {
            AdultAccountDirectory.setCustomBlockedEntriesForTests(
                listOf("https://x.com/CustomOnlyFansGirl", "Spicy Creator Name", "@badpage99")
            )

            val byHandle = AdultAccountDirectory.inspect("Profile: @customonlyfansgirl · 12K followers", isSocialApp = false)
            assertTrue("Custom handle pasted as x.com URL must block immediately on any app", byHandle.shouldBlockImmediately)
            assertTrue(byHandle.matchedTags.any { it.contains("customonlyfansgirl") })

            val byName = AdultAccountDirectory.inspect("Watching Spicy Creator Name live", isSocialApp = false)
            assertTrue("Custom creator display name must block immediately", byName.shouldBlockImmediately)

            val bySecondHandle = AdultAccountDirectory.inspect("Resumed window showing @badpage99", isSocialApp = true)
            assertTrue("Custom @handle must block immediately on resume", bySecondHandle.shouldBlockImmediately)

            val unrelated = AdultAccountDirectory.inspect("Normal news article about football", isSocialApp = true)
            assertFalse("Unrelated safe text must not match custom blocklist", unrelated.shouldBlockImmediately)
        } finally {
            AdultAccountDirectory.setCustomBlockedEntriesForTests(emptyList())
        }
    }

    @Test
    fun behindProtectionVerification_recoversWhenSafeFramesConfirmedAndHoldsOnExplicit() {
        val engine = ProtectionDecisionEngine()
        val policy = strictPolicy().copy(minDisplayDurationMs = 0L, recoverySafeFramesRequired = 2)
        val pkg = "com.twitter.android"

        val explicitFrame = ClassificationResult(
            scores = mapOf("EXPLICIT" to 0.90f),
            predictedCategory = ContentCategory.EXPLICIT.name,
            confidence = 0.90f,
            pornScore = 0.90f,
            explicitScore = 0.90f,
            isExplicit = true,
            processingDurationMs = 1L,
            modelVersion = "test-model",
            successful = true,
            packageName = pkg
        )
        val safeFrame = ClassificationResult(
            scores = mapOf("NON_EXPLICIT" to 0.92f),
            predictedCategory = ContentCategory.NON_EXPLICIT.name,
            confidence = 0.92f,
            safeScore = 0.92f,
            isExplicit = false,
            processingDurationMs = 1L,
            modelVersion = "test-model",
            successful = true,
            packageName = pkg
        )

        // 1. Trigger protection with 2 explicit frames
        val p1 = engine.evaluate(explicitFrame, pkg, protectionEnabled = true, isExcludedPackage = false, policy = policy)
        assertEquals(OverlayState.PENDING, p1.targetOverlayState)
        val p2 = engine.evaluate(explicitFrame, pkg, protectionEnabled = true, isExcludedPackage = false, policy = policy)
        assertEquals(DecisionDirective.TRIGGER_PROTECTION, p2.directive)
        assertTrue(p2.shouldShowOverlay)

        // 2. First safe check behind protection enters RECOVERING (does not hide yet)
        val r1 = engine.evaluate(safeFrame, pkg, protectionEnabled = true, isExcludedPackage = false, policy = policy)
        assertEquals(DecisionDirective.ENTER_RECOVERING, r1.directive)
        assertEquals(OverlayState.RECOVERING, r1.targetOverlayState)
        assertFalse(r1.shouldHideOverlay)

        // 3. If explicit content is still behind protection, recovery resets and stays PROTECTED
        val hold = engine.evaluate(explicitFrame, pkg, protectionEnabled = true, isExcludedPackage = false, policy = policy)
        assertEquals(DecisionDirective.MAINTAIN_PROTECTION, hold.directive)
        assertEquals(OverlayState.PROTECTED, hold.targetOverlayState)
        assertFalse(hold.shouldHideOverlay)

        // 4. Two consecutive confirmed safe checks behind protection clear the overlay
        val r2 = engine.evaluate(safeFrame, pkg, protectionEnabled = true, isExcludedPackage = false, policy = policy)
        assertEquals(DecisionDirective.ENTER_RECOVERING, r2.directive)
        val cleared = engine.evaluate(safeFrame, pkg, protectionEnabled = true, isExcludedPackage = false, policy = policy)
        assertEquals(DecisionDirective.CLEAR_PROTECTION, cleared.directive)
        assertEquals(OverlayState.HIDDEN, cleared.targetOverlayState)
        assertTrue(cleared.shouldHideOverlay)
    }

    @Test
    fun protectedAppPolicy_blocksRedditXTelegramChromeAndBrowsersFromExclusion() {
        val mustNeverExclude = listOf(
            "com.reddit.frontpage",
            "com.twitter.android",
            "org.telegram.messenger",
            "org.thunderdog.challegram",
            "com.android.chrome",
            "org.mozilla.firefox",
            "com.brave.browser",
            "com.opera.browser",
            "com.sec.android.app.sbrowser",
            "com.custom.mini.browser"
        )
        for (pkg in mustNeverExclude) {
            assertTrue("$pkg must be non-excludable", ProtectedAppPolicy.isNonExcludable(null, pkg))
        }

        assertFalse(ProtectedAppPolicy.isNonExcludable(null, "com.spotify.music"))
        assertFalse(ProtectedAppPolicy.isNonExcludable(null, "com.google.android.calculator"))

        val filtered = ProtectedAppPolicy.filterAllowedExclusions(
            null,
            setOf("com.reddit.frontpage", "com.twitter.android", "org.telegram.messenger", "com.android.chrome", "com.spotify.music")
        )
        assertEquals(setOf("com.spotify.music"), filtered)
    }

    @Test
    fun lockscreenAndAodPackages_areIgnoredAsTransientSoShieldSurvivesSleepUnlock() {
        val lockPackages = listOf(
            "com.android.systemui",
            "com.android.keyguard",
            "com.miui.aod",
            "com.miui.keyguard",
            "com.samsung.android.app.aodservice",
            "com.samsung.android.keyguard",
            "com.oplus.keyguard"
        )
        for (pkg in lockPackages) {
            assertTrue("$pkg must be ignored as transient overlay", ActiveWindowResolver.isTransientSystemOverlay(pkg))
        }
        assertFalse(ActiveWindowResolver.isTransientSystemOverlay("com.twitter.android"))
    }

    @Test
    fun safeFrameHeuristics_identifiesDarkUiAndCoolScenesWithoutSkinToneBias() {
        val w = 32
        val h = 32
        // 1. Dark-mode UI screen (near-black solid)
        val darkUiPixels = IntArray(w * h) { 0xFF101216.toInt() }
        val darkRes = SafeFrameHeuristics.analyzePixels(darkUiPixels, w, h)
        assertTrue(darkRes.executed)
        assertTrue("Dark-mode UI should be confirmed safe", darkRes.isFlatOrDarkUiScreen)
        assertTrue(darkRes.isConfirmedSafeUiOrCoolScene)

        // 2. Cool blue/green outdoor scene (sky + grass)
        val coolPixels = IntArray(w * h) { idx ->
            if (idx < (w * h) / 2) 0xFF2A7BD8.toInt() else 0xFF2E8B57.toInt()
        }
        val coolRes = SafeFrameHeuristics.analyzePixels(coolPixels, w, h)
        assertTrue("Cool blue/green non-human scene should be confirmed safe", coolRes.isCoolNonHumanScene)
        assertTrue(coolRes.isConfirmedSafeUiOrCoolScene)

        // 3. Light peach skin tone -> must NOT be falsely classified as flat/cool non-human
        val lightSkinPixels = IntArray(w * h) { 0xFFE5B89B.toInt() }
        val lightRes = SafeFrameHeuristics.analyzePixels(lightSkinPixels, w, h)
        assertFalse("Light skin tone must not trigger cool/flat UI veto", lightRes.isConfirmedSafeUiOrCoolScene)

        // 4. Deep dark-brown skin tone -> must NOT be falsely classified as flat/cool non-human
        val deepSkinPixels = IntArray(w * h) { 0xFF5C3824.toInt() }
        val deepRes = SafeFrameHeuristics.analyzePixels(deepSkinPixels, w, h)
        assertFalse("Deep dark-brown skin tone must not trigger cool/flat UI veto", deepRes.isConfirmedSafeUiOrCoolScene)
    }

    @Test
    fun proactiveShieldGate_decidesWhenToCastAndWhenNotToCast() {
        ProactiveShieldGate.clearMemory()
        val pkg = "com.instagram.android"

        // 1. Single-model Stage 1 hallucination refuted by Stage 2 SFW -> SAFE_DO_NOT_CAST
        val stage1Hallucination = ClassificationResult(
            scores = mapOf("porn" to 0.80f),
            predictedCategory = ContentCategory.NUDITY.name,
            confidence = 0.80f,
            pornScore = 0.80f,
            sexyScore = 0.04f,
            stage2Triggered = true,
            stage2NsfwScore = 0.10f,
            frameHash = "1234567890abcdef",
            processingDurationMs = 15L,
            modelVersion = "test",
            successful = true,
            packageName = pkg
        )
        val hallucinationFused = fuse(
            VisualEvidence(
                predictedCategory = ContentCategory.NUDITY.name,
                confidence = 0.80f,
                pornScore = 0.80f,
                sexyScore = 0.04f,
                stage2Triggered = true,
                stage2NsfwScore = 0.10f
            ),
            ""
        )
        val verdictHallucination = ProactiveShieldGate.evaluatePreCast(
            result = stage1Hallucination,
            fused = hallucinationFused,
            contextEvidence = ContextVerificationEvidence(executed = true),
            packageName = pkg,
            nowElapsedMs = 10_000L
        )
        assertEquals(ProactiveShieldAction.SAFE_DO_NOT_CAST, verdictHallucination.action)

        // 2. Borderline single-model disagreement -> HOLD_AND_VERIFY (do not cast yet!)
        val borderline = stage1Hallucination.copy(
            pornScore = 0.68f,
            confidence = 0.68f,
            sexyScore = 0.20f,
            stage2NsfwScore = 0.36f
        )
        val borderlineFused = fuse(
            VisualEvidence(
                predictedCategory = ContentCategory.NUDITY.name,
                confidence = 0.68f,
                pornScore = 0.68f,
                nudityScore = 0.68f,
                sexyScore = 0.20f,
                stage2Triggered = true,
                stage2NsfwScore = 0.36f
            ),
            ""
        )
        val verdictBorderline = ProactiveShieldGate.evaluatePreCast(
            result = borderline,
            fused = borderlineFused,
            contextEvidence = ContextVerificationEvidence(executed = true),
            packageName = pkg,
            nowElapsedMs = 10_000L
        )
        assertEquals(ProactiveShieldAction.HOLD_AND_VERIFY, verdictBorderline.action)

        // 2b. Single-model Stage 1 false positive with Stage 2 SFW (s2=0.28) -> SAFE_DO_NOT_CAST
        val stage1FalsePositive = stage1Hallucination.copy(
            pornScore = 0.76f,
            confidence = 0.76f,
            sexyScore = 0.12f,
            stage2NsfwScore = 0.28f
        )
        val fpFused = fuse(
            VisualEvidence(
                predictedCategory = ContentCategory.NUDITY.name,
                confidence = 0.76f,
                pornScore = 0.76f,
                nudityScore = 0.76f,
                sexyScore = 0.12f,
                stage2Triggered = true,
                stage2NsfwScore = 0.28f
            ),
            ""
        )
        val verdictFp = ProactiveShieldGate.evaluatePreCast(
            result = stage1FalsePositive,
            fused = fpFused,
            contextEvidence = ContextVerificationEvidence(executed = true),
            packageName = pkg,
            nowElapsedMs = 10_000L
        )
        assertEquals(ProactiveShieldAction.SAFE_DO_NOT_CAST, verdictFp.action)

        // 3. Text-dense chat/article screen veto in MultimodalFusionEngine
        val textDenseCtx = ContextVerificationEvidence(
            executed = true,
            ocrTextFound = true,
            ocrCharCount = 120,
            ocrBlockCount = 7,
            nlpScore = OnDeviceNlpContextClassifier.classify("Breaking news update and comments from readers today")
        )
        val textDenseFused = fuse(
            VisualEvidence(
                predictedCategory = ContentCategory.NUDITY.name,
                confidence = 0.72f,
                pornScore = 0.55f,
                stage2Triggered = true,
                stage2NsfwScore = 0.52f
            ),
            "Breaking news update and comments from readers today",
            textDenseCtx
        )
        assertFalse("Text-dense non-sexual UI screen must not intervene", textDenseFused.shouldIntervene)
        assertTrue(textDenseFused.corroboratingModalities.contains("TEXT_DENSE_UI_VETO"))

        // 4. Genuine dual-model explicit porn -> CAST_SHIELD
        val realExplicit = ClassificationResult(
            scores = mapOf("porn" to 0.88f),
            predictedCategory = ContentCategory.EXPLICIT.name,
            confidence = 0.88f,
            pornScore = 0.88f,
            explicitScore = 0.88f,
            stage2Triggered = true,
            stage2NsfwScore = 0.84f,
            frameHash = "abcdef0123456789",
            processingDurationMs = 15L,
            modelVersion = "test",
            successful = true,
            packageName = pkg
        )
        val realFused = fuse(
            VisualEvidence(
                predictedCategory = ContentCategory.EXPLICIT.name,
                confidence = 0.88f,
                pornScore = 0.88f,
                explicitScore = 0.88f,
                stage2Triggered = true,
                stage2NsfwScore = 0.84f
            ),
            ""
        )
        val verdictReal = ProactiveShieldGate.evaluatePreCast(
            result = realExplicit,
            fused = realFused,
            contextEvidence = ContextVerificationEvidence(executed = true),
            packageName = pkg,
            nowElapsedMs = 10_000L
        )
        assertEquals(ProactiveShieldAction.CAST_SHIELD, verdictReal.action)

        // 5. After user taps "Check Screen Safety" and clears a safe frame, identical hash is not immediately re-cast
        ProactiveShieldGate.recordClearedSafeFrame(pkg, "00ff00ff00ff00ff", nowElapsedMs = 10_000L)
        val clearedAgain = ProactiveShieldGate.evaluatePreCast(
            result = realExplicit.copy(pornScore = 0.75f, stage2NsfwScore = 0.65f, frameHash = "00ff00ff00ff00ff"),
            fused = realFused,
            contextEvidence = ContextVerificationEvidence(executed = true),
            packageName = pkg,
            nowElapsedMs = 12_000L
        )
        assertEquals(ProactiveShieldAction.SAFE_DO_NOT_CAST, clearedAgain.action)
        ProactiveShieldGate.clearMemory()
    }
}
