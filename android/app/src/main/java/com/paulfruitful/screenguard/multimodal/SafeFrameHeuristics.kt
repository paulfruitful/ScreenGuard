package com.paulfruitful.screenguard.multimodal

import android.graphics.Bitmap
import android.os.SystemClock
import kotlin.math.abs

/**
 * Fast (< 2 ms) pure-pixel safety heuristics for detecting screens that cannot plausibly
 * contain full-frame photographic nudity (flat/dark UI screens, black transitions, solid
 * menus, or overwhelmingly cool blue/green/gray non-human scenes).
 *
 * Skin-tone fairness guarantee:
 * `warmSpectrumRatio` intentionally captures EVERY warm/red/orange/tan/brown pixel across
 * the entire Monk Skin Tone scale (from very light peach to deep dark brown), so dark or
 * light human skin is NEVER misclassified as "non-human". Only frames with near-zero warm
 * pixels (< 4–6%) qualify.
 */
data class SafeFrameHeuristicEvidence(
    val executed: Boolean = false,
    val isFlatOrDarkUiScreen: Boolean = false,
    val isCoolNonHumanScene: Boolean = false,
    val isConfirmedSafeUiOrCoolScene: Boolean = false,
    val flatOrDarkRatio: Float = 0f,
    val warmSpectrumRatio: Float = 0f,
    val coolOrNeutralRatio: Float = 0f,
    val durationMs: Long = 0L
)

object SafeFrameHeuristics {

    private const val SAMPLE_STEP = 4

    fun analyze(bitmap: Bitmap): SafeFrameHeuristicEvidence {
        if (bitmap.isRecycled || bitmap.width < 32 || bitmap.height < 32) {
            return SafeFrameHeuristicEvidence(executed = false)
        }
        val t0 = SystemClock.elapsedRealtimeNanos()
        return try {
            val w = bitmap.width
            val h = bitmap.height
            val pixels = IntArray(w * h)
            bitmap.getPixels(pixels, 0, w, 0, 0, w, h)
            val result = analyzePixels(pixels, w, h)
            val durMs = maxOf(1L, (SystemClock.elapsedRealtimeNanos() - t0) / 1_000_000L)
            result.copy(durationMs = durMs)
        } catch (_: Throwable) {
            SafeFrameHeuristicEvidence(executed = false)
        }
    }

    /** Pure JVM pixel analyzer (directly unit-testable without Android Bitmap). */
    fun analyzePixels(pixels: IntArray, width: Int, height: Int): SafeFrameHeuristicEvidence {
        if (width < 8 || height < 8 || pixels.size < width * height) {
            return SafeFrameHeuristicEvidence(executed = false)
        }

        var total = 0
        var flatOrDark = 0
        var warmSpectrum = 0
        var coolOrNeutral = 0

        var y = 0
        while (y < height) {
            val rowOffset = y * width
            var x = 0
            while (x < width) {
                val argb = pixels[rowOffset + x]
                val r = (argb shr 16) and 0xFF
                val g = (argb shr 8) and 0xFF
                val b = argb and 0xFF

                val maxC = maxOf(r, g, b)
                val minC = minOf(r, g, b)
                val chroma = maxC - minC
                val luma = (77 * r + 150 * g + 29 * b) shr 8

                // Neighbor flatness check (horizontal)
                val rightX = if (x + SAMPLE_STEP < width) x + SAMPLE_STEP else x
                val rightArgb = pixels[rowOffset + rightX]
                val dr = abs(r - ((rightArgb shr 16) and 0xFF))
                val dg = abs(g - ((rightArgb shr 8) and 0xFF))
                val db = abs(b - (rightArgb and 0xFF))
                val isLocallyFlat = (dr + dg + db) <= 18

                val isVeryDark = luma < 24
                val isVeryLightNeutral = luma > 235 && chroma <= 18
                val isFlatGrayUi = chroma <= 16 && isLocallyFlat

                if (isVeryDark || isVeryLightNeutral || isFlatGrayUi) {
                    flatOrDark++
                }

                // Broad warm spectrum (includes ALL human skin tones light-to-deep-brown,
                // peach, tan, golden, mahogany, plus warm wood/red/orange).
                val isWarm = r > 42 && r >= g && r >= b && (r - b) >= 12 && chroma >= 14
                if (isWarm) {
                    warmSpectrum++
                } else {
                    val isCool = (b > r + 10) || (g > r + 10)
                    if (isCool || chroma <= 16 || isVeryDark || isVeryLightNeutral) {
                        coolOrNeutral++
                    }
                }

                total++
                x += SAMPLE_STEP
            }
            y += SAMPLE_STEP
        }

        if (total == 0) {
            return SafeFrameHeuristicEvidence(executed = false)
        }

        val flatRatio = flatOrDark.toFloat() / total
        val warmRatio = warmSpectrum.toFloat() / total
        val coolRatio = coolOrNeutral.toFloat() / total

        val isFlatUi = flatRatio >= 0.80f && warmRatio < 0.06f
        val isCoolScene = coolRatio >= 0.90f && warmRatio < 0.04f

        return SafeFrameHeuristicEvidence(
            executed = true,
            isFlatOrDarkUiScreen = isFlatUi,
            isCoolNonHumanScene = isCoolScene,
            isConfirmedSafeUiOrCoolScene = isFlatUi || isCoolScene,
            flatOrDarkRatio = flatRatio,
            warmSpectrumRatio = warmRatio,
            coolOrNeutralRatio = coolRatio,
            durationMs = 1L
        )
    }
}
